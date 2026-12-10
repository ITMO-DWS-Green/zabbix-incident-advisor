<?php declare(strict_types = 0);

$table = (new CTableInfo())
	->setHeader(['Сервис', 'Оценка аномальности', 'Время измерения'])
	->setHeadingColumn(0)
	->setNoDataMessage($data['has_fresh_scores'] ? 'Отклонений не обнаружено' : 'Нет свежих оценок аномальности');

foreach ($data['deviations'] as $row) {
	$service = $data['can_view_graph']
		? new CLink($row['service'], (new CUrl('history.php'))
			->setArgument('action', HISTORY_GRAPH)
			->setArgument('itemids', [$row['itemid']]))
		: $row['service'];

	$table->addRow([
		$service,
		formatFloat($row['score'], ['decimals' => 3]),
		zbx_date2str('H:i:s', $row['clock'])
	]);
}

(new CWidgetView($data))->addItem($table)->show();
