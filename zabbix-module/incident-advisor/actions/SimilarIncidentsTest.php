<?php declare(strict_types = 1);

use Modules\IncidentAdvisor\Actions\SimilarIncidents;

require __DIR__.'/SimilarIncidents.php';

const ZBX_PROBLEM_UPDATE_MESSAGE = 4;
class API {
	public static function Event(): self { return new self(); }
	public function get(array $params): array {
		if ($params['eventids'] !== ['1', '2', '3'] || !in_array('message', $params['select_acknowledges'], true)) {
			throw new RuntimeException('Unexpected event.get');
		}
		return [['eventid' => '1', 'acknowledges' => [
			['action' => 6, 'clock' => 2, 'message' => '<pool restored>'],
			['action' => 4, 'clock' => 3, 'message' => '[incident-advisor] automatic diagnosis'],
			['action' => 2, 'clock' => 4, 'message' => 'no message action']
		]], ['eventid' => '2', 'acknowledges' => []]];
	}
}

$result = SimilarIncidents::withComments([['eventIds' => ['1', '2']], ['eventIds' => ['3']]]);
if (!$result[0]['commentsAvailable'] || array_column($result[0]['comments'], 'message') !== ['<pool restored>']
		|| $result[1]['commentsAvailable'] || $result[1]['comments'] !== [] || SimilarIncidents::withComments([]) !== []) {
	throw new RuntimeException('Unexpected engineer comments');
}
print "Similar incident comments passed\n";
