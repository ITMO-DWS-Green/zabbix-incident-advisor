<?php declare(strict_types = 0);

namespace Modules\IncidentAdvisor\Actions;

use CController;
use CControllerResponseData;

/** Чтение: zabbix.php?action=incidentadvisor.api.get&path=/api/incidents */
class ApiGet extends CController {

	private int $status = 200;

	protected function init(): void {
		$this->disableCsrfValidation();
	}

	protected function checkInput(): bool {
		return $this->validateInput(['path' => 'required|string']);
	}

	protected function checkPermissions(): bool {
		return $this->getUserType() >= USER_TYPE_ZABBIX_USER;
	}

	protected function doAction(): void {
		$path = $this->getInput('path');
		[$this->status, $body] = ServiceClient::forward('GET', $path);
		if ($this->status === 200 && preg_match('#^/api/incidents/[a-f0-9-]+/similar$#i', explode('?', $path, 2)[0])) {
			$body = json_encode(SimilarIncidents::withComments(json_decode($body, true, 512, JSON_THROW_ON_ERROR)));
		}
		http_response_code($this->status);
		$this->setResponse(new CControllerResponseData(['main_block' => $body]));
	}
}
