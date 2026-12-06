<?php declare(strict_types = 0);

namespace Modules\IncidentAdvisor\Actions;

use API;
use CWebUser;

/** event.get работает с правами текущего пользователя Zabbix, включая доступ к оповещениям. */
final class PostmortemHistory {

	public static function load(array $problem_ids): ?array {
		$options = [
			'output' => ['eventid', 'r_eventid'],
			'selectAcknowledges' => ['clock', 'userid', 'username', 'action', 'message', 'old_severity', 'new_severity'],
			'selectAlerts' => ['alertid', 'clock', 'subject', 'alerttype', 'status'],
			'preservekeys' => true
		];
		$events = self::events($problem_ids, $options);
		if (array_diff($problem_ids, array_keys($events)) && CWebUser::getType() < USER_TYPE_SUPER_ADMIN) {
			return null;
		}

		$recovery_ids = array_unique(array_filter(array_column($events, 'r_eventid')));
		$recoveries = $recovery_ids ? self::events(array_values($recovery_ids), $options) : [];
		$history = [];
		foreach ($problem_ids as $id) {
			$problem = $events[$id] ?? [];
			$recovery_id = $problem['r_eventid'] ?? '0';
			$entries = [];
			foreach ([$problem, $recoveries[$recovery_id] ?? []] as $event) {
				foreach ($event['acknowledges'] ?? [] as $update) {
					$entries[] = self::update($update);
				}
				foreach ($event['alerts'] ?? [] as $alert) {
					$command = (int) $alert['alerttype'] === ALERT_TYPE_COMMAND;
					$status = match ((int) $alert['status']) {
						ALERT_STATUS_SENT => $command ? 'выполнена' : 'отправлено',
						ALERT_STATUS_NOT_SENT => $command ? 'не выполнена' : 'не отправлено',
						ALERT_STATUS_FAILED => 'ошибка',
						ALERT_STATUS_NEW => 'в очереди',
						default => 'статус '.$alert['status']
					};
					$label = ($command ? 'Удалённая команда' : 'Оповещение').' #'.$alert['alertid'].' · '.$status;
					if (!$command && ($alert['subject'] ?? '') !== '') {
						$label .= ' · '.$alert['subject'];
					}
					$entries[] = ['clock' => $alert['clock'], 'summary' => $label, 'message' => null, 'type' => $command ? 'ACTION' : 'NOTICE'];
				}
			}
			$history[] = ['eventId' => $id, 'entries' => $entries,
				'complete' => $problem && (!$recovery_id || isset($recoveries[$recovery_id]))];
		}
		return $history;
	}

	private static function events(array $ids, array $options): array {
		$events = API::Event()->get(['eventids' => $ids] + $options);
		if (!is_array($events)) {
			throw new \RuntimeException('event.get failed');
		}
		return $events;
	}

	private static function update(array $update): array {
		$mask = (int) $update['action'];
		$labels = [];
		$actions = [
			ZBX_PROBLEM_UPDATE_CLOSE => 'запрос на закрытие',
			ZBX_PROBLEM_UPDATE_ACKNOWLEDGE => 'подтверждение проблемы',
			ZBX_PROBLEM_UPDATE_MESSAGE => 'комментарий',
			ZBX_PROBLEM_UPDATE_SEVERITY => 'изменение важности',
			ZBX_PROBLEM_UPDATE_UNACKNOWLEDGE => 'отмена подтверждения',
			ZBX_PROBLEM_UPDATE_SUPPRESS => 'подавление проблемы',
			ZBX_PROBLEM_UPDATE_UNSUPPRESS => 'отмена подавления',
			ZBX_PROBLEM_UPDATE_RANK_TO_CAUSE => 'отметка как причины',
			ZBX_PROBLEM_UPDATE_RANK_TO_SYMPTOM => 'отметка как симптома'
		];
		foreach ($actions as $bit => $label) {
			if ($mask & $bit) {
				if ($bit === ZBX_PROBLEM_UPDATE_SEVERITY) {
					$label .= ' '.$update['old_severity'].' → '.$update['new_severity'];
				}
				$labels[] = $label;
				$mask &= ~$bit;
			}
		}
		if ($mask || !$labels) {
			$labels[] = 'действие Zabbix '.$mask;
		}
		$actor = ($update['username'] ?? '') !== '' ? $update['username'] : 'пользователь #'.$update['userid'];
		$advisor_note = (int) $update['action'] === ZBX_PROBLEM_UPDATE_MESSAGE
			&& str_starts_with($update['message'], '[incident-advisor] ');
		return ['clock' => $update['clock'], 'summary' => $advisor_note ? $actor : $actor.' · '.implode(', ', $labels),
			'message' => $update['message'], 'type' => $advisor_note ? 'ADVISOR_COMMENT' : 'ACTION'];
	}
}
