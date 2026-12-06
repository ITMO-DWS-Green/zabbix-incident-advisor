<?php declare(strict_types = 0);

namespace Modules\IncidentAdvisor\Actions;

use CControllerResponseData;

class CoverageView extends IncidentsView {

	protected function doAction(): void {
		[$status, $body] = ServiceClient::forward('GET', '/api/coverage');
		$response = new CControllerResponseData([
			'coverage' => $status === 200 ? json_decode($body, true) : null,
			'csrf_token' => \CCsrfTokenHelper::get('incidentadvisor.api.post')
		]);
		$response->setTitle(_('Покрытие'));
		$this->setResponse($response);
	}
}
