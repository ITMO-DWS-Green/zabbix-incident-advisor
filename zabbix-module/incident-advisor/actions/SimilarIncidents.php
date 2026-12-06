<?php declare(strict_types = 1);

namespace Modules\IncidentAdvisor\Actions;

use API;

/** Читает комментарии от имени открывшего карточку пользователя Zabbix. */
class SimilarIncidents {
	public static function withComments(array $matches): array {
		if (!$matches) {
			return [];
		}
		$eventids = array_unique(array_merge(...array_column($matches, 'eventIds')));
		try {
			$events = API::Event()->get([
				'eventids' => array_values($eventids),
				'output' => ['eventid'],
				'select_acknowledges' => ['action', 'clock', 'message']
			]);
		}
		catch (\Exception $e) {
			$events = [];
		}
		$by_event = array_column($events ?: [], 'acknowledges', 'eventid');
		foreach ($matches as &$match) {
			$match['commentsAvailable'] = true;
			$comments = [];
			foreach ($match['eventIds'] as $eventid) {
				if (!isset($by_event[$eventid])) {
					$match['commentsAvailable'] = false;
					continue;
				}
				foreach ($by_event[$eventid] as $entry) {
					$message = trim($entry['message'] ?? '');
					if (((int) $entry['action'] & ZBX_PROBLEM_UPDATE_MESSAGE) && $message !== ''
							&& !str_starts_with($message, '[incident-advisor]')) {
						$comments[] = ['eventId' => (string) $eventid, 'clock' => (int) $entry['clock'], 'message' => $message];
					}
				}
			}
			usort($comments, static fn($a, $b) => $b['clock'] <=> $a['clock']);
			$match['comments'] = $comments;
		}
		return $matches;
	}
}
