<?php declare(strict_types = 0);

namespace Modules\IncidentAdvisor\Actions;

use CWebUser;

/**
 * Пересылает запрос интерфейса в Java-сервис. Пропускает только пути /api/..., добавляет общий токен
 * и имя пользователя Zabbix — сервис доверяет этому прокси, а не браузеру.
 */
class ServiceClient {

	public static function forward(string $method, string $path, ?string $body = null): array {
		if (!preg_match('#^/api/[A-Za-z0-9/_\-?=&.%]*\z#', $path) || strpos($path, '..') !== false) {
			return [400, json_encode(['error' => 'bad path'])];
		}

		// Reject ambiguous path encodings instead of trying to predict how curl, a proxy and
		// the servlet container will each decode or normalize them. Query encoding is unaffected.
		$uri_path = explode('?', $path, 2)[0];
		if (strpos($uri_path, '%') !== false || strpos($uri_path, '//') !== false
				|| preg_match('#(?:^|/)\.(?:/|$)#', $uri_path)) {
			return [400, json_encode(['error' => 'bad path'])];
		}
		if (($uri_path === '/api/evaluation/runs' || strpos($uri_path, '/api/evaluation/runs/') === 0)
				&& CWebUser::getType() < USER_TYPE_ZABBIX_ADMIN) {
			return [403, json_encode(['error' => 'forbidden'])];
		}
		if (rtrim($uri_path, '/') === '/api/coverage') {
			// Область чтения задаёт сессия Zabbix, в том числе при прямом обращении к прокси.
			$hosts = \API::Host()->get(['output' => ['hostid'], 'monitored_hosts' => true]);
			if (!is_array($hosts)) {
				return [502, json_encode(['error' => 'Не удалось получить список доступных хостов'])];
			}
			// При большом числе хостов список может не поместиться в URL.
			$method = 'POST';
			$body = json_encode(array_column($hosts, 'hostid'));
		}
		$preview_trigger = false;
		$create_trigger = false;
		if (strpos($uri_path, '/api/coverage/items/') === 0) {
			if (!preg_match('#^/api/coverage/items/([1-9][0-9]*)/(trigger-preview|create-trigger)\z#', $path, $match)) {
				return [404, json_encode(['error' => 'Неизвестное действие с метрикой.'])];
			}
			$item_id = $match[1];
			$preview_trigger = $method === 'GET' && $match[2] === 'trigger-preview';
			$create_trigger = $method === 'POST' && $match[2] === 'create-trigger';
			if (!$preview_trigger && !$create_trigger) {
				return [405, json_encode(['error' => 'Неподходящий метод запроса.'])];
			}
			if (!self::canAccessItem($item_id, $create_trigger)) {
				return [403, json_encode(['error' => 'Нет прав на запрошенное действие с метрикой.'])];
			}
		}

		if (preg_match('#^(/api/incidents/[a-fA-F0-9-]+)/postmortem/?\z#', $uri_path, $m)) {
			if ($method !== 'GET') {
				return [405, json_encode(['error' => 'Для скачивания используйте GET'])];
			}
			return self::postmortem($m[1]);
		}
		return self::request($method, $path, $body);
	}

	private static function postmortem(string $incident_path): array {
		[$status, $body] = self::request('GET', $incident_path);
		if ($status !== 200) {
			return [$status, $body];
		}
		$incident = json_decode($body, true, 512, JSON_BIGINT_AS_STRING);
		if (empty($incident['problems']) || !isset($incident['revision'])) {
			return [502, json_encode(['error' => 'Не удалось прочитать карточку инцидента'])];
		}
		if ($incident['status'] !== 'RESOLVED') {
			return [409, json_encode(['error' => 'Инцидент ещё открыт'])];
		}
		try {
			$history = PostmortemHistory::load(array_column($incident['problems'], 'eventId'));
		}
		catch (\Exception $e) {
			return [502, json_encode(['error' => 'Не удалось прочитать историю событий Zabbix'])];
		}
		if ($history === null) {
			return [403, json_encode(['error' => 'Нет доступа ко всем событиям инцидента'])];
		}
		return self::request('POST', $incident_path.'/postmortem',
			json_encode(['revision' => $incident['revision'], 'history' => $history], JSON_THROW_ON_ERROR));
	}

	private static function request(string $method, string $path, ?string $body = null): array {
		$config = require __DIR__.'/../config.php';
		$ch = curl_init(rtrim($config['service_url'], '/').$path);
		$headers = [
			'Content-Type: application/json',
			'X-Advisor-Token: '.$config['service_token'],
			'X-Advisor-User: '.(CWebUser::$data['username'] ?? '')
		];
		if ($create_trigger || ($path === '/api/settings/retention' && CWebUser::getType() >= USER_TYPE_ZABBIX_ADMIN)) {
			$token = getenv('INCIDENT_ADVISOR_RETENTION_TOKEN')
				?: trim((string) @file_get_contents('/advisor-admin/token'));
			if ($token !== '') {
				$headers[] = ($create_trigger ? 'X-Advisor-Trigger-Token: ' : 'X-Advisor-Retention-Token: ').$token;
			}
		}
		curl_setopt_array($ch, [
			CURLOPT_CUSTOMREQUEST => $method,
			CURLOPT_RETURNTRANSFER => true,
			CURLOPT_HTTPHEADER => $headers,
			CURLOPT_TIMEOUT => $config['timeout'],
			CURLOPT_CONNECTTIMEOUT => 3
		]);
		if ($body !== null) {
			curl_setopt($ch, CURLOPT_POSTFIELDS, $body);
		}

		$response = curl_exec($ch);
		if ($response === false) {
			$error = curl_error($ch);
			curl_close($ch);
			return [502, json_encode(['error' => 'Сервис недоступен: '.$error])];
		}
		$status = curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
		curl_close($ch);

		if ($preview_trigger && $status === 200) {
			$preview = json_decode($response, true);
			if (!is_array($preview)) {
				return [502, json_encode(['error' => 'Не удалось прочитать предпросмотр.'])];
			}
			$preview['canCreate'] = self::canAccessItem($item_id, true);
			$response = json_encode($preview);
		}
		return [$status, $response === '' ? 'null' : $response];
	}

	private static function canAccessItem(string $item_id, bool $edit): bool {
		if ($edit && (CWebUser::getType() < USER_TYPE_ZABBIX_ADMIN
				|| !CWebUser::checkAccess(\CRoleHelper::UI_CONFIGURATION_HOSTS))) {
			return false;
		}
		$items = \API::Item()->get(['itemids' => [$item_id], 'output' => ['itemid'],
			'monitored' => true, 'webitems' => true, 'editable' => $edit]);
		return is_array($items) && count($items) === 1;
	}
}
