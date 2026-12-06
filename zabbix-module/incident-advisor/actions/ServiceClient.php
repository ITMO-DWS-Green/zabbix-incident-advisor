<?php declare(strict_types = 0);

namespace Modules\IncidentAdvisor\Actions;

use API;
use CRoleHelper;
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
		$apply_trigger = $method === 'POST' && preg_match('#^/api/noisy-triggers/([1-9][0-9]*)/apply\z#', $uri_path, $m);
		$list_triggers = $method === 'GET' && $uri_path === '/api/noisy-triggers';
		if (($uri_path === '/api/noisy-triggers' || strpos($uri_path, '/api/noisy-triggers/') === 0)
				&& !$apply_trigger && !$list_triggers) {
			return [404, json_encode(['error' => 'unknown trigger action'])];
		}
		if ($apply_trigger && (!self::canConfigureTriggers() || !self::triggerIds([$m[1]], true))) {
			return [403, json_encode(['error' => 'Нет прав на изменение триггера.'])];
		}

		$config = require __DIR__.'/../config.php';
		$ch = curl_init(rtrim($config['service_url'], '/').$path);
		$headers = [
			'Content-Type: application/json',
			'X-Advisor-Token: '.$config['service_token'],
			'X-Advisor-User: '.(CWebUser::$data['username'] ?? '')
		];
		if ($apply_trigger || ($path === '/api/settings/retention' && CWebUser::getType() >= USER_TYPE_ZABBIX_ADMIN)) {
			$token = getenv('INCIDENT_ADVISOR_RETENTION_TOKEN')
				?: trim((string) @file_get_contents('/advisor-admin/token'));
			if ($token !== '') {
				$headers[] = ($apply_trigger ? 'X-Advisor-Trigger-Token: ' : 'X-Advisor-Retention-Token: ').$token;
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

		if ($list_triggers && $status === 200) {
			$report = json_decode($response, true);
			if (!isset($report['rows']) || !is_array($report['rows'])) {
				return [502, json_encode(['error' => 'Некорректный ответ сервиса.'])];
			}
			$ids = array_column($report['rows'], 'triggerId');
			$visible = self::triggerIds($ids, false);
			$editable = self::canConfigureTriggers() ? self::triggerIds($ids, true) : [];
			$rows = [];
			foreach ($report['rows'] as $row) {
				if (isset($visible[$row['triggerId']])) {
					$row['canApply'] = isset($editable[$row['triggerId']]);
					$rows[] = $row;
				}
			}
			$report['rows'] = $rows;
			$response = json_encode($report);
		}
		return [$status, $response === '' ? 'null' : $response];
	}

	private static function canConfigureTriggers(): bool {
		return CWebUser::getType() >= USER_TYPE_ZABBIX_ADMIN && CWebUser::checkAccess(CRoleHelper::UI_CONFIGURATION_HOSTS);
	}

	private static function triggerIds(array $ids, bool $editable): array {
		return $ids ? API::Trigger()->get(['triggerids' => $ids, 'output' => ['triggerid'],
			'editable' => $editable, 'preservekeys' => true]) : [];
	}
}
