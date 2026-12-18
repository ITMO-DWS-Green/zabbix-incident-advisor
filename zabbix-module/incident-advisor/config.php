<?php declare(strict_types = 0);

/**
 * Где Java-сервис и с каким токеном к нему ходить. Значения — из переменных окружения
 * контейнера zabbix-web (см. compose.yaml), иначе значения для разработки.
 */
$service_token = getenv('ADVISOR_UI_TOKEN');
if ($service_token === false || $service_token === '') {
	$service_token = getenv('INCIDENT_ADVISOR_TOKEN');
}

return [
	'service_url' => getenv('INCIDENT_ADVISOR_URL') ?: 'http://advisor:8080',
	'service_token' => $service_token === false || $service_token === '' ? 'dev-ui-token' : $service_token,
	'timeout' => 15
];
