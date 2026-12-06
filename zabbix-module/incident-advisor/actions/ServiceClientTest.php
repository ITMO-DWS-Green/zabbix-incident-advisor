<?php declare(strict_types = 1);

// Standalone test: php ServiceClientTest.php. No Zabbix installation or service required.
namespace {
	const USER_TYPE_ZABBIX_USER = 1;
	const USER_TYPE_ZABBIX_ADMIN = 2;
	const USER_TYPE_SUPER_ADMIN = 3;

	class CWebUser {
		public static array $data = ['username' => 'test'];
		public static int $type = USER_TYPE_ZABBIX_USER;
		public static bool $configure = true;
		public static function checkAccess($rule): bool { return self::$configure; }

		public static function getType(): int {
			return self::$type;
		}
	}
	class CRoleHelper {
		const UI_CONFIGURATION_HOSTS = 'configuration.hosts';
	}

	class API {
		public static array $hosts = [];

		public static function Host(): self { return new self(); }
		public static function Item(): self { return new self(); }

		public function get(array $params): array {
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

	function curl_init($url) {
		$GLOBALS['forwarded'][] = ['url' => $url];
		return count($GLOBALS['forwarded']) - 1;
	}
	function curl_setopt_array($ch, $options) { $GLOBALS['forwarded'][$ch]['options'] = $options; }
	function curl_setopt($ch, $option, $value) { $GLOBALS['forwarded'][$ch]['options'][$option] = $value; }
	function curl_exec($ch) { return '{"ok":true}'; }
	function curl_getinfo($ch, $option) { return 200; }
	function curl_close($ch) {}

	require __DIR__.'/ServiceClient.php';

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
	print "ServiceClient tests passed\n";
}
