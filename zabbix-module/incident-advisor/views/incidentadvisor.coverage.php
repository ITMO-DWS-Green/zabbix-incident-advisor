<?php declare(strict_types = 0);

/** @var array $data */
$page = (new CHtmlPage())
	->setTitle(_('Покрытие'))
	->setControls((new CList())
		->addItem(new CLink(_('Инциденты'), 'zabbix.php?action=incidentadvisor.view'))
		->addItem(new CLink(_('Обновить'), 'zabbix.php?action=incidentadvisor.coverage')));

$report = $data['coverage'];
$content = (new CDiv())->setId('incident-advisor-coverage')->setAttribute('data-csrf', $data['csrf_token']);
if ($report === null) {
	$content->addItem(_('Не удалось загрузить покрытие мониторинга. Попробуйте обновить страницу.'));
}
elseif ($report['hostCount'] === 0) {
	$content->addItem(_('Нет доступных хостов под мониторингом.'));
}
else {
	$content->addItem(new CTag('p', true, sprintf(_('Проверено хостов — %d, числовых метрик — %d.'),
		$report['hostCount'], $report['metricCount'])));
	$sections = [
		'metricsWithoutTriggers' => _('Метрики без действующих триггеров'),
		'hostsWithoutLogs' => _('Хосты без поддерживаемых лог-элементов'),
		'unsupportedItems' => _('Элементы в состоянии «Не поддерживается»'),
		'hostsWithoutLinks' => _('Хосты без связей в карте Advisor')
	];
	foreach ($sections as $field => $title) {
		$rows = $report[$field];
		$section = (new CTag('details', true))
			->setId($field)
			->addItem(new CTag('summary', true, $rows === null ? $title : $title.' ('.count($rows).')'));
		if ($field === 'metricsWithoutTriggers') {
			$section->setAttribute('open', 'open');
		}
		if ($field === 'hostsWithoutLogs') {
			$section->addItem(new CTag('p', true, _('Источником логов считается элемент типа «Лог» или текстовый элемент с тегом component: logs.')));
		}
		if ($field === 'hostsWithoutLinks') {
			$section->addItem(new CTag('p', true, _('Учитываются входящие и исходящие связи между доступными хостами.')));
		}
		if ($rows === null) {
			$section->addItem(new CTag('p', true, _('Карта связей пока недоступна.')));
		}
		elseif (!$rows) {
			$section->addItem(new CTag('p', true, _('Пропусков не найдено.')));
		}
		else {
			$item_rows = $field === 'metricsWithoutTriggers' || $field === 'unsupportedItems';
			$columns = $item_rows ? [_('Хост'), _('Элемент'), _('Ключ')] : [_('Хост')];
			if ($field === 'metricsWithoutTriggers') {
				$columns[] = _('Предлагаемый триггер');
			}
			$table = (new CTableInfo())->setHeader($columns);
			foreach ($rows as $row) {
				$cells = $item_rows ? [$row['host'], $row['name'], $row['key']] : [$row];
				if ($field === 'metricsWithoutTriggers') {
					$cells[] = (new CDiv())->addItem((new CTag('button', true, _('Предпросмотр')))
						->setAttribute('type', 'button')->setAttribute('data-preview-item', $row['itemId']));
				}
				$table->addRow($cells);
			}
			$section->addItem($table);
		}
		$content->addItem($section);
	}
}

$page->addItem($content)->show();
