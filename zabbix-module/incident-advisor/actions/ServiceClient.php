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

	public static function canTuneTriggers(): bool {
		return CWebUser::getType() >= USER_TYPE_ZABBIX_ADMIN && CWebUser::checkAccess(CRoleHelper::UI_CONFIGURATION_HOSTS);
	}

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
		if (($uri_path === '/api/evaluation/runs' || strpos($uri_path, '/api/evaluation/runs/') === 0
				|| strpos($uri_path, '/api/evaluation/feedback/') === 0)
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
		$apply_trigger = $method === 'POST' && preg_match('#^/api/noisy-triggers/([1-9][0-9]*)/apply\z#', $uri_path, $m);
		$list_triggers = $method === 'GET' && $uri_path === '/api/noisy-triggers';
		if (($uri_path === '/api/noisy-triggers' || strpos($uri_path, '/api/noisy-triggers/') === 0)
				&& !$apply_trigger && !$list_triggers) {
			return [404, json_encode(['error' => 'unknown trigger action'])];
		}
		if ($apply_trigger && (!self::canConfigureTriggers() || !self::triggerIds([$m[1]], true))) {
			return [403, json_encode(['error' => 'Нет прав на изменение триггера.'])];
		}

		$tuning_apply = $method === 'POST' && preg_match('#^/api/trigger-tuning/([0-9]+)/apply$#D', $uri_path, $trigger);
		if ($tuning_apply && (!self::canTuneTriggers() || !\API::Trigger()->get([
				'triggerids' => [$trigger[1]], 'editable' => true, 'output' => ['triggerid']
		]))) {
			return [403, json_encode(['error' => 'Нет прав на изменение этого триггера'])];
		}
		if ($method === 'GET' && preg_match('#^/api/trigger-tuning/events/([0-9]+)$#D', $uri_path, $event)
				&& !\API::Event()->get(['eventids' => [$event[1]], 'output' => ['eventid']])) {
			return [403, json_encode(['error' => 'Нет доступа к событию'])];
		}

		if (preg_match('#^(/api/incidents/[a-fA-F0-9-]+)/postmortem/?\z#', $uri_path, $m)) {
			if ($method !== 'GET') {
				return [405, json_encode(['error' => 'Для скачивания используйте GET'])];
			}
			return self::postmortem($m[1]);
		}
		if ($uri_path === '/api/shift-summary') {
			return $method === 'GET' ? self::shiftSummary($path)
				: [405, json_encode(['error' => 'Откройте сводку методом GET.'])];
		}
		if (strpos($uri_path, '/api/shift-summary/') === 0) {
			return [404, json_encode(['error' => 'unknown path'])];
		}
		[$status, $response] = self::request($method, $path, $body, $create_trigger || $apply_trigger, (bool) $tuning_apply);
		if ($preview_trigger && $status === 200) {
			$preview = json_decode($response, true);
			if (!is_array($preview)) {
				return [502, json_encode(['error' => 'Не удалось прочитать предпросмотр.'])];
			}
			$preview['canCreate'] = self::canAccessItem($item_id, true);
			$response = json_encode($preview);
		}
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
		return [$status, $response];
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

	private static function shiftSummary(string $path): array {
		parse_str(parse_url($path, PHP_URL_QUERY) ?? '', $query);
		$from = filter_var($query['from'] ?? null, FILTER_VALIDATE_INT);
		$to = filter_var($query['to'] ?? null, FILTER_VALIDATE_INT);
		if ($from === false || $to === false || $from < 0 || $to <= $from || $to > time()) {
			return [400, json_encode(['error' => 'Проверьте начало и конец прошедшей смены.'])];
		}
		$query = '?from='.$from.'&to='.$to;
		$fields = ['source' => 0, 'object' => 0, 'value' => 1, 'output' => ['eventid']];
		// Внутренний API Zabbix применяет права дежурного на хосты и теги, включая архивные события.
		$events = \API::Event()->get($fields + ['problem_time_from' => $from, 'problem_time_till' => $to - 1,
			'limit' => 10001]);
		if (!is_array($events)) {
			return [502, json_encode(['error' => 'Не удалось прочитать события Zabbix.'])];
		}
		if (count($events) > 10000) {
			return [413, json_encode(['error' => 'За этот период больше 10 000 событий. Выберите более короткий период.'])];
		}
		$problems = array_column($events, 'eventid');
		[$status, $body] = self::request('GET', '/api/shift-summary/analysis-events'.$query);
		if ($status !== 200) {
			return [$status, $body];
		}
		$candidates = json_decode($body, true);
		if (!is_array($candidates)) {
			return [502, json_encode(['error' => 'Не удалось прочитать список разборов.'])];
		}
		$analyses = array_intersect($candidates, $problems);
		// Разбор мог закончиться в эту смену, даже если его проблемы закрылись до её начала.
		foreach (array_chunk(array_diff($candidates, $problems), 500) as $batch) {
			$visible = \API::Event()->get($fields + ['eventids' => $batch]);
			if (!is_array($visible)) {
				return [502, json_encode(['error' => 'Не удалось проверить доступ к событиям разбора.'])];
			}
			$analyses = array_merge($analyses, array_column($visible, 'eventid'));
		}
		return self::request('POST', '/api/shift-summary'.$query,
			json_encode(['problems' => $problems, 'analyses' => array_values($analyses)]));
	}

	private static function request(string $method, string $path, ?string $body = null, bool $trigger_write = false,
			bool $tuning_apply = false): array {
		$config = require __DIR__.'/../config.php';
		$ch = curl_init(rtrim($config['service_url'], '/').$path);
		$headers = [
			'Content-Type: application/json',
			'X-Advisor-Token: '.$config['service_token'],
			'X-Advisor-User: '.(CWebUser::$data['username'] ?? '')
		];
		if ($tuning_apply) {
			$token = getenv('INCIDENT_ADVISOR_TRIGGER_TUNING_TOKEN')
				?: trim((string) @file_get_contents('/advisor-admin/trigger-tuning-token'));
			if ($token !== '') {
				$headers[] = 'X-Advisor-Trigger-Tuning-Token: '.$token;
			}
		}
		if ($trigger_write || ($path === '/api/settings/retention' && CWebUser::getType() >= USER_TYPE_ZABBIX_ADMIN)) {
			$token = getenv('INCIDENT_ADVISOR_RETENTION_TOKEN')
				?: trim((string) @file_get_contents('/advisor-admin/token'));
			if ($token !== '') {
				$headers[] = ($trigger_write ? 'X-Advisor-Trigger-Token: ' : 'X-Advisor-Retention-Token: ').$token;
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

	private static function canConfigureTriggers(): bool {
		return CWebUser::getType() >= USER_TYPE_ZABBIX_ADMIN && CWebUser::checkAccess(CRoleHelper::UI_CONFIGURATION_HOSTS);
	}

	private static function triggerIds(array $ids, bool $editable): array {
		return $ids ? API::Trigger()->get(['triggerids' => $ids, 'output' => ['triggerid'],
			'editable' => $editable, 'preservekeys' => true]) : [];
	}
}
