<?php declare(strict_types = 0);

/**
 * @var CView $this
 * @var array $data
 */

(new CHtmlPage())
	->setTitle($data['noise'] ? 'Шумные триггеры' : _('Incident advisor'))
	->setControls(new CLink(_('Покрытие'), 'zabbix.php?action=incidentadvisor.coverage'))
	->addItem(
		(new CDiv())
			->setId('incident-advisor')
			->setAttribute('data-page', $data['noise'] ? 'noise' : 'incidents')
			->setAttribute('data-csrf', $data['csrf_token'])
			->setAttribute('data-can-manage-retention', $data['can_manage_retention'] ? '1' : '0')
			->setAttribute('data-can-tune-triggers', $data['can_tune_triggers'] ? '1' : '0')
			->setAttribute('data-can-write', $data['can_write'] ? '1' : '0')
	)
	->show();
