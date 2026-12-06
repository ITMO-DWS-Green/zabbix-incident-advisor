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

	class API {
		public static array $events = [];
		public static array $requests = [];

		public static function Event(): self { return new self(); }
		public function get(array $options): array {
			self::$requests[] = $options;
			return array_intersect_key(self::$events, array_flip($options['eventids']));
		}
	}

	class CWebUser {
		public static array $data = ['username' => 'test'];
		public static int $type = USER_TYPE_ZABBIX_USER;

		public static function getType(): int {
			return self::$type;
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
	function curl_exec($ch) { return array_shift($GLOBALS['responses']) ?? '{"ok":true}'; }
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
		'/api/evaluation/runs/123/extra'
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
	print "ServiceClient tests passed\n";
}
