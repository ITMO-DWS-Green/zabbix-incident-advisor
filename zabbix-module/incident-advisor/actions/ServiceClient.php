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

		if ($uri_path === '/api/shift-summary') {
			return $method === 'GET' ? self::shiftSummary($path)
				: [405, json_encode(['error' => 'Откройте сводку методом GET.'])];
		}
		if (strpos($uri_path, '/api/shift-summary/') === 0) {
			return [404, json_encode(['error' => 'unknown path'])];
		}
		return self::send($method, $path, $body);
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
		[$status, $body] = self::send('GET', '/api/shift-summary/analysis-events'.$query);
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
		return self::send('POST', '/api/shift-summary'.$query,
			json_encode(['problems' => $problems, 'analyses' => array_values($analyses)]));
	}

	private static function send(string $method, string $path, ?string $body = null): array {
		$config = require __DIR__.'/../config.php';
		$ch = curl_init(rtrim($config['service_url'], '/').$path);
		$headers = [
			'Content-Type: application/json',
			'X-Advisor-Token: '.$config['service_token'],
			'X-Advisor-User: '.(CWebUser::$data['username'] ?? '')
		];
		if ($path === '/api/settings/retention' && CWebUser::getType() >= USER_TYPE_ZABBIX_ADMIN) {
			$token = getenv('INCIDENT_ADVISOR_RETENTION_TOKEN')
				?: trim((string) @file_get_contents('/advisor-admin/token'));
			if ($token !== '') {
				$headers[] = 'X-Advisor-Retention-Token: '.$token;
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
}
