<?php declare(strict_types = 0);

namespace Modules\AdvisorDeviations\Actions;

use API;
use CControllerDashboardWidgetView;
use CControllerResponseData;
use CRoleHelper;

class WidgetView extends CControllerDashboardWidgetView {

	private const SCORE_KEY = 'advisor.anomaly.score';
	private const ANOMALY_THRESHOLD = 4;
	private const MAX_AGE_SECONDS = 60;

	protected function doAction(): void {
		$items = API::Item()->get([
			'output' => ['itemid', 'lastvalue', 'lastclock'],
			'selectHosts' => ['name'],
			'monitored' => true,
			'filter' => [
				'key_' => self::SCORE_KEY,
				'value_type' => ITEM_VALUE_TYPE_FLOAT
			]
		]);

		$now = time();
		$has_fresh_scores = false;
		$deviations = [];

		foreach ($items as $item) {
			$clock = (int) $item['lastclock'];
			$score = (float) $item['lastvalue'];

			if ($clock < $now - self::MAX_AGE_SECONDS || $clock > $now || !is_finite($score)) {
				continue;
			}

			$has_fresh_scores = true;

			if ($score > self::ANOMALY_THRESHOLD) {
				$deviations[] = [
					'itemid' => $item['itemid'],
					'service' => $item['hosts'][0]['name'],
					'score' => $score,
					'clock' => $clock
				];
			}
		}

		usort($deviations, static fn(array $left, array $right): int =>
			$right['score'] <=> $left['score'] ?: strnatcasecmp($left['service'], $right['service'])
		);

		$this->setResponse(new CControllerResponseData([
			'name' => $this->getInput('name', $this->widget->getDefaultName()),
			'deviations' => $deviations,
			'has_fresh_scores' => $has_fresh_scores,
			'can_view_graph' => $this->checkAccess(CRoleHelper::UI_MONITORING_LATEST_DATA),
			'user' => ['debug_mode' => $this->getDebugMode()]
		]));
	}
}
