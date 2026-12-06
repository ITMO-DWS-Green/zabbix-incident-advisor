<?php declare(strict_types = 0);

namespace Modules\IncidentAdvisor\Actions;

use CController;
use CControllerResponseData;
use CCsrfTokenHelper;

/** Страница модуля. Вся отрисовка — в assets/js/incident-advisor.js. */
class IncidentsView extends CController {

	protected function init(): void {
		$this->disableCsrfValidation();
	}

	protected function checkInput(): bool {
		return true;
	}

	protected function checkPermissions(): bool {
		return $this->getUserType() >= USER_TYPE_ZABBIX_USER;
	}

	protected function doAction(): void {
		$noise = $this->getAction() === 'incidentadvisor.noise';
		$response = new CControllerResponseData([
			'noise' => $noise,
			'csrf_token' => CCsrfTokenHelper::get('incidentadvisor.api.post'),
			'can_tune_triggers' => ServiceClient::canTuneTriggers(),
			'can_manage_retention' => $this->getUserType() >= USER_TYPE_ZABBIX_ADMIN,
			'can_write' => $this->getUserType() >= USER_TYPE_ZABBIX_USER
		]);
		$response->setTitle($noise ? 'Шумные триггеры' : _('Incident advisor'));
		$this->setResponse($response);
	}
}
