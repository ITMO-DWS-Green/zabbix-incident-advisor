<?php declare(strict_types = 1);

// Standalone test: php ServiceClientTest.php. No Zabbix installation or service required.
namespace {
	const USER_TYPE_ZABBIX_USER = 1;
	const USER_TYPE_ZABBIX_ADMIN = 2;
	const USER_TYPE_SUPER_ADMIN = 3;

	const ZBX_PROBLEM_UPDATE_CLOSE = 1, ZBX_PROBLEM_UPDATE_ACKNOWLEDGE = 2, ZBX_PROBLEM_UPDATE_MESSAGE = 4,
		ZBX_PROBLEM_UPDATE_SEVERITY = 8, ZBX_PROBLEM_UPDATE_UNACKNOWLEDGE = 16, ZBX_PROBLEM_UPDATE_SUPPRESS = 32,
		ZBX_PROBLEM_UPDATE_UNSUPPRESS = 64, ZBX_PROBLEM_UPDATE_RANK_TO_CAUSE = 128, ZBX_PROBLEM_UPDATE_RANK_TO_SYMPTOM = 256;
	const ALERT_TYPE_COMMAND = 1, ALERT_STATUS_NOT_SENT = 0, ALERT_STATUS_SENT = 1, ALERT_STATUS_FAILED = 2,
		ALERT_STATUS_NEW = 3;

	class CWebUser {
		public static bool $configureHosts = true;
		public static function checkAccess(string $rule): bool {
			return self::$configure && self::$configureHosts && $rule === CRoleHelper::UI_CONFIGURATION_HOSTS;
		}

		public static array $data = ['username' => 'test'];
		public static int $type = USER_TYPE_ZABBIX_USER;
		public static bool $configure = true;

		public static function getType(): int {
			return self::$type;
		}

	}

	class CRoleHelper {
		const UI_CONFIGURATION_HOSTS = 'configuration.hosts';
	}

	class API {
		public static bool $editable = false;
		public static array $hosts = [];
		public static array $events = [];
		public static array $requests = [];
		public static array $calls = [];
		public static array $answers = [];

		public static function Event(): self { return new self(); }

		public static function Trigger(): self { return new self(); }
		public static function Host(): self { return new self(); }
		public static function Item(): self { return new self(); }

		public function get(array $params) {
			if (self::$answers) {
				self::$calls[] = $params;
				return array_shift(self::$answers);
			}
			if (($params['eventids'] ?? null) === ['123']) return [['eventid' => '123']];
			if (isset($params['eventids'])) {
				self::$requests[] = $params;
				return array_intersect_key(self::$events, array_flip($params['eventids']));
			}
			if (($params['triggerids'] ?? null) === ['7']) return self::$editable ? [['triggerid' => '7']] : [];
			if (isset($params['triggerids'])) {
				$allowed = $params['editable'] ? ['42'] : ['42', '43'];
				return array_fill_keys(array_intersect($params['triggerids'], $allowed), true);
			}
			if (isset($params['itemids'])) {
				$id = $params['itemids'][0];
				return $id === '42' || ($id === '41' && !$params['editable']) ? [['itemid' => $id]] : [];
			}
			if ($params !== ['output' => ['hostid'], 'monitored_hosts' => true]) {
				throw new \RuntimeException('Expected monitored host IDs');
			}
			return self::$hosts;
		}
	}
}

namespace Modules\IncidentAdvisor\Actions {
	// Intercept curl before any network traffic and record the forwarded request.
	const CURLOPT_CUSTOMREQUEST = 1;
	const CURLOPT_RETURNTRANSFER = 2;
	const CURLOPT_HTTPHEADER = 3;
	const CURLOPT_TIMEOUT = 4;
	const CURLOPT_CONNECTTIMEOUT = 5;
	const CURLOPT_POSTFIELDS = 6;
	const CURLINFO_RESPONSE_CODE = 7;
	$GLOBALS['forwarded'] = [];
	$GLOBALS['responses'] = [];

	function curl_init($url) {
		$GLOBALS['forwarded'][] = ['url' => $url];
		return count($GLOBALS['forwarded']) - 1;
	}
	function curl_setopt_array($ch, $options) { $GLOBALS['forwarded'][$ch]['options'] = $options; }
	function curl_setopt($ch, $option, $value) { $GLOBALS['forwarded'][$ch]['options'][$option] = $value; }
	function curl_exec($ch) {
		if (isset($GLOBALS['reply'])) return $GLOBALS['reply'];
		if ($GLOBALS['responses']) return array_shift($GLOBALS['responses']);
		return str_contains($GLOBALS['forwarded'][$ch]['url'], '/shift-summary/analysis-events?')
			? '[10,20,30]' : '{"ok":true}';
	}
	function curl_getinfo($ch, $option) { return 200; }
	function curl_close($ch) {}

	require __DIR__.'/ServiceClient.php';
	require __DIR__.'/PostmortemHistory.php';

	function check_request(string $method, string $path, int $type, int $expected): void {
		\CWebUser::$type = $type;
		$before = count($GLOBALS['forwarded']);
		[$status] = ServiceClient::forward($method, $path, $method === 'POST' ? '{}' : null);
		if ($status !== $expected || count($GLOBALS['forwarded']) !== $before + ($expected === 200 ? 1 : 0)) {
			throw new \RuntimeException("$method $path type=$type: expected $expected, got $status");
		}
		if ($expected === 200) {
			$request = $GLOBALS['forwarded'][$before];
			if (substr($request['url'], -strlen($path)) !== $path
					|| $request['options'][CURLOPT_CUSTOMREQUEST] !== $method) {
				throw new \RuntimeException("Forwarded request changed: $method $path");
			}
		}
	}

	$protected = [
		'/api/evaluation/runs', '/api/evaluation/runs?limit=50&offset=0',
		'/api/evaluation/runs?', '/api/evaluation/runs/',
		'/api/evaluation/runs/123?x=%2Fapi%2Fevaluation%2Fruns',
		'/api/evaluation/runs/123/extra', '/api/evaluation/feedback/weekly', '/api/evaluation/feedback/weekly?x=1'
	];
	$ambiguous = [
		'/api/evaluation/%72uns', '/api/%65valuation/runs', '/api/evaluation/runs%2f123',
		'/api/evaluation/runs%252f123', '/api/evaluation%2fruns',
		'/api/evaluation%252fruns', '/api/evaluation/runs%3bfoo',
		'/api/evaluation/runs;foo', '/api/evaluation//runs', '/api//evaluation/runs',
		'/api/./evaluation/runs', '/api/evaluation/./runs', '/api/x/../evaluation/runs',
		'/api/evaluation/%2e%2e/evaluation/runs', '/api/evaluation%5cruns',
		'/api/evaluation/runs#fragment', "/api/evaluation/runs\n", 'https://example.com/api/evaluation/runs'
	];
	$ordinary = [
		'/api/incidents', '/api/incidents?query=%2Fapi%2Fevaluation%2Fruns',
		'/api/evaluation', '/api/evaluation?path=/api/evaluation/runs',
		'/api/evaluation/runs-extra', '/api/evaluation/runs2', '/api/settings/retention'
	];
	foreach (['GET', 'POST'] as $method) {
		foreach ($protected as $path) {
			check_request($method, $path, USER_TYPE_ZABBIX_USER, 403);
			check_request($method, $path, USER_TYPE_ZABBIX_ADMIN, 200);
			check_request($method, $path, USER_TYPE_SUPER_ADMIN, 200);
		}
		foreach ($ambiguous as $path) {
			check_request($method, $path, USER_TYPE_ZABBIX_USER, 400);
			check_request($method, $path, USER_TYPE_ZABBIX_ADMIN, 400);
		}
		foreach ($ordinary as $path) {
			check_request($method, $path, USER_TYPE_ZABBIX_USER, 200);
		}
	}
	foreach ([[], [['hostid' => '42']]] as $hosts) {
		\API::$hosts = $hosts;
		foreach (['GET', 'POST'] as $method) {
			[$status] = ServiceClient::forward($method, '/api/coverage?hostids=100', '["100"]');
			$options = end($GLOBALS['forwarded'])['options'];
			if ($status !== 200 || $options[CURLOPT_CUSTOMREQUEST] !== 'POST'
					|| json_decode($options[CURLOPT_POSTFIELDS], true) !== array_column($hosts, 'hostid')) {
				throw new \RuntimeException('Coverage must use the hosts visible to the current session');
			}
		}
	}
	$prefix = '/api/coverage/items/';
	$write = $prefix.'42/create-trigger';
	$read = $prefix.'42/trigger-preview';
	check_request('GET', $write, USER_TYPE_SUPER_ADMIN, 405);
	check_request('POST', $write, USER_TYPE_ZABBIX_USER, 403);
	check_request('POST', $prefix.'41/create-trigger', USER_TYPE_ZABBIX_ADMIN, 403);
	check_request('GET', $prefix.'40/trigger-preview', USER_TYPE_ZABBIX_ADMIN, 403);
	\CWebUser::$configure = false;
	check_request('POST', $write, USER_TYPE_ZABBIX_ADMIN, 403);
	\CWebUser::$configure = true;
	putenv('INCIDENT_ADVISOR_RETENTION_TOKEN=unit-test-token');
	check_request('GET', $read, USER_TYPE_ZABBIX_USER, 200);
	[$status, $preview] = ServiceClient::forward('GET', $read);
	if (json_decode($preview, true)['canCreate'] || in_array('X-Advisor-Trigger-Token: unit-test-token',
			end($GLOBALS['forwarded'])['options'][CURLOPT_HTTPHEADER], true)) {
		throw new \RuntimeException('Read-only preview must not grant write access');
	}
	check_request('POST', $write, USER_TYPE_ZABBIX_ADMIN, 200);
	if (!in_array('X-Advisor-Trigger-Token: unit-test-token', end($GLOBALS['forwarded'])['options'][CURLOPT_HTTPHEADER], true)) {
		throw new \RuntimeException('Approved write must carry the trigger credential');
	}

	function expect(bool $condition, string $reason): void {
		if (!$condition) throw new \RuntimeException($reason);
	}

	$path = '/api/incidents/abcd/postmortem';
	$card = '{"status":"RESOLVED","revision":2,"problems":[{"eventId":12},{"eventId":13}]}';
	\API::$events = [
		12 => ['eventid' => '12', 'r_eventid' => '55', 'acknowledges' => [
			['userid' => '7', 'username' => 'Иван', 'action' => '14', 'message' => 'Проверили базу',
				'clock' => '100', 'old_severity' => '4', 'new_severity' => '3']]],
		13 => ['eventid' => '13', 'r_eventid' => '0'],
		55 => ['eventid' => '55', 'alerts' => [
			['alertid' => '99', 'clock' => '103', 'subject' => 'Восстановление', 'alerttype' => '0', 'status' => '2']]]
	];
	$GLOBALS['responses'] = [$card, '{"markdown":"draft"}'];
	\CWebUser::$type = USER_TYPE_ZABBIX_USER;
	[$code, $body] = ServiceClient::forward('GET', $path);
	expect($code === 200 && json_decode($body, true)['markdown'] === 'draft', 'Draft not returned');
	$render = end($GLOBALS['forwarded']);
	$payload = json_decode($render['options'][CURLOPT_POSTFIELDS], true);
	expect($render['options'][CURLOPT_CUSTOMREQUEST] === 'POST' && $payload['revision'] === 2, 'Wrong revision');
	[$first, $second] = $payload['history'];
	expect(\API::$requests[0]['eventids'] === [12, 13] && \API::$requests[1]['eventids'] === ['55'], 'Wrong events');
	expect($first['complete'] && $second['complete'] && $second['entries'] === [], 'Lost per-problem history');
	[$update, $alert] = $first['entries'];
	expect($update['type'] === 'ACTION' && $update['message'] === 'Проверили базу' && str_contains($update['summary'],
		'Иван · подтверждение проблемы, комментарий, изменение важности 4 → 3'), 'Combined update lost');
	expect($alert['type'] === 'NOTICE' && $alert['summary'] === 'Оповещение #99 · ошибка · Восстановление', 'Recovery alert lost');

	unset(\API::$events[13]);
	$GLOBALS['responses'] = [$card];
	[$code] = ServiceClient::forward('GET', $path);
	expect($code === 403, 'Restricted event was exported');
	\CWebUser::$type = USER_TYPE_SUPER_ADMIN;
	$GLOBALS['responses'] = [$card];
	ServiceClient::forward('GET', $path);
	$render = end($GLOBALS['forwarded']);
	expect(!json_decode($render['options'][CURLOPT_POSTFIELDS], true)['history'][1]['complete'], 'Missing history hidden');
	$before = count($GLOBALS['forwarded']);
	[$code] = ServiceClient::forward('POST', $path, '{"history":[]}');
	expect($code === 405 && $before === count($GLOBALS['forwarded']), 'Browser supplied its own history');

	$shift = '/api/shift-summary?from=100&to=200';
	check_request('POST', $shift, USER_TYPE_ZABBIX_USER, 405);
	check_request('GET', '/api/shift-summary/analysis-events?from=100&to=200', USER_TYPE_ZABBIX_USER, 404);
	check_request('GET', '/api/shift-summary?from=200&to=100', USER_TYPE_ZABBIX_USER, 400);
	\API::$answers = [[['eventid' => '10']], [['eventid' => '20']]];
	[$status] = ServiceClient::forward('GET', $shift.'&eventids=30');
	$request = end($GLOBALS['forwarded']);
	if ($status !== 200 || \API::$calls[0]['problem_time_till'] !== 199
			|| \API::$calls[1]['eventids'] !== [20, 30]
			|| !str_ends_with($request['url'], $shift) || $request['options'][CURLOPT_CUSTOMREQUEST] !== 'POST'
			|| json_decode($request['options'][CURLOPT_POSTFIELDS], true)
				!== ['problems' => ['10'], 'analyses' => [10, '20']]) {
		throw new \RuntimeException('Сводка должна использовать события текущей сессии, включая поздние разборы.');
	}
	\API::$answers = [false];
	check_request('GET', $shift, USER_TYPE_ZABBIX_USER, 502);

	$GLOBALS['reply'] = '{"rows":[{"triggerId":"41"},{"triggerId":"42"},{"triggerId":"43"}]}';
	foreach ([USER_TYPE_ZABBIX_USER, USER_TYPE_ZABBIX_ADMIN] as $type) {
		\CWebUser::$type = $type;
		[$status, $body] = ServiceClient::forward('GET', '/api/noisy-triggers?shortMinutes=5');
		$rows = json_decode($body, true)['rows'];
		if ($status !== 200 || array_column($rows, 'triggerId') !== ['42', '43']
				|| array_column($rows, 'canApply') !== [$type === USER_TYPE_ZABBIX_ADMIN, false]) {
			throw new \RuntimeException('Incorrect trigger visibility or write permission.');
		}
	}
	putenv('INCIDENT_ADVISOR_RETENTION_TOKEN=module-test-token');
	check_request('GET', '/api/noisy-triggers/42/apply', USER_TYPE_ZABBIX_ADMIN, 404);
	check_request('GET', '/api/noisy-triggers/', USER_TYPE_ZABBIX_USER, 404);
	check_request('POST', '/api/noisy-triggers/42/apply', USER_TYPE_ZABBIX_USER, 403);
	check_request('POST', '/api/noisy-triggers/43/apply', USER_TYPE_ZABBIX_ADMIN, 403);
	check_request('POST', '/api/noisy-triggers/42/apply', USER_TYPE_ZABBIX_ADMIN, 200);
	$headers = end($GLOBALS['forwarded'])['options'][CURLOPT_HTTPHEADER];
	if (!in_array('X-Advisor-Trigger-Token: module-test-token', $headers, true)) {
		throw new \RuntimeException('Missing trigger authorization.');
	}

	$apply = '/api/trigger-tuning/7/apply';
	putenv('INCIDENT_ADVISOR_TRIGGER_TUNING_TOKEN=unit-test-secret');
	check_request('GET', '/api/trigger-tuning/events/123', USER_TYPE_ZABBIX_USER, 200);
	check_request('GET', '/api/trigger-tuning/events/321', USER_TYPE_ZABBIX_USER, 403);
	check_request('POST', $apply, USER_TYPE_ZABBIX_ADMIN, 403);
	\API::$editable = true;
	check_request('POST', $apply, USER_TYPE_ZABBIX_USER, 403);
	\CWebUser::$configureHosts = false;
	check_request('POST', $apply, USER_TYPE_ZABBIX_ADMIN, 403);
	\CWebUser::$configureHosts = true;
	check_request('POST', $apply.'?review=1', USER_TYPE_ZABBIX_ADMIN, 200);
	$admin_headers = end($GLOBALS['forwarded'])['options'][CURLOPT_HTTPHEADER];
	if (!in_array('X-Advisor-Trigger-Tuning-Token: unit-test-secret', $admin_headers, true)) {
		throw new \RuntimeException('Missing scoped credential for confirmed change');
	}
	check_request('POST', '/api/incidents', USER_TYPE_ZABBIX_ADMIN, 200);
	if (in_array('X-Advisor-Trigger-Tuning-Token: unit-test-secret', end($GLOBALS['forwarded'])['options'][CURLOPT_HTTPHEADER], true)) {
		throw new \RuntimeException('Scoped credential forwarded to unrelated endpoint');
	}
	print "ServiceClient tests passed\n";
}
