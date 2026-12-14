import unittest
import os
from pathlib import Path
import sys
from unittest.mock import patch

from score_event_replay import answers, instant_key
from score_holdout_replay import live_answers
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "docs/evaluation/147"))
from holdout_stand import local_docker


class ReplayScoringTest(unittest.TestCase):
    def test_explicit_context_wins_and_resulting_socket_is_pinned(self):
        with patch.dict(os.environ, {"DOCKER_CONTEXT": "lab", "DOCKER_HOST": "unix:///ignored"}, clear=True):
            with patch("holdout_stand.command", return_value="ssh://remote") as inspect:
                with self.assertRaises(RuntimeError):
                    local_docker()
                self.assertIn("lab", inspect.call_args.args)
            with patch("holdout_stand.command", return_value="unix:///chosen"):
                cli, env = local_docker()
                self.assertEqual(cli, ["docker", "--host", "unix:///chosen"])
                self.assertNotIn("DOCKER_CONTEXT", env)
                self.assertNotIn("DOCKER_HOST", env)

    def test_primary_vote_and_simultaneous_publications(self):
        def answer(host, at):
            return {"first": {"top": host, "top3": [host], "published": at}}
        whole = "2026-12-10T00:00:00Z"
        episodes = [answer("a", "2026-12-10T00:00:00.000000001Z"), answer("b", whole)]
        score = answers(episodes, {"a"}, 3)
        self.assertEqual(score["top"], "a")
        self.assertEqual(score["published"], "b")
        self.assertFalse(score["publishedHit"])
        episodes.append(answer("a", whole))
        double = answers(episodes, {"a", "b"}, 3)
        self.assertFalse(double["publishedHit"])
        self.assertTrue(double["exactSet"])

    def test_missing_event_analysis_and_named_answer_have_different_outcomes(self):
        expected = {"a"}
        self.assertEqual(answers([], expected, 0)["outcome"], "no_event")
        self.assertEqual(answers([], expected, 1)["outcome"], "no_incident")
        self.assertEqual(answers([{"first": None}], expected, 1)["outcome"], "no_analysis")
        self.assertEqual(answers([{"first": {"top": None, "published": "2026-12-10T00:00:00Z"}}], expected, 1)["outcome"], "abstain")

    def test_holdout_counts_pending_owner_and_orders_by_saved_publication(self):
        def instant(second):
            return f"2026-12-10T00:00:{second:02d}Z"
        def reply(host, computed, published):
            return {"diagnosis": {"source": host}, "suspects": [host], "completed": instant(computed),
                    "published": instant(published)}
        window = {"events": [1, 2, 3], "timeTill": instant(30), "owners": [
            {"id": "second", "start": instant(2)}, {"id": "pending", "start": instant(1)},
            {"id": "third", "start": instant(3)}], "first": {
                "second": reply("computed-first", 9, 15), "third": reply("saved-first", 10, 12)}}
        score = live_answers(window, {"saved-first"})
        self.assertEqual((score["ids"], score["outcome"], score["top"]), (3, "no_analysis", ""))
        self.assertEqual((score["published"], score["publishedHit"]), ("saved-first", True))
        self.assertEqual(instant_key("2026-12-10T01:00:12.123456789+01:00"),
                         instant_key("2026-12-10T00:00:12.123456789Z"))
        window["timeTill"] = instant(11)
        self.assertEqual(live_answers(window, {"saved-first"})["published"], "")


if __name__ == "__main__":
    unittest.main()
