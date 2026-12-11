import unittest

from score_event_replay import answers


class ReplayScoringTest(unittest.TestCase):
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


if __name__ == "__main__":
    unittest.main()
