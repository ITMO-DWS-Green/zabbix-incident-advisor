import unittest
from unittest.mock import patch

import setup


class AnomalySetupTest(unittest.TestCase):
    def test_upgrades_an_existing_host_and_can_resume_after_partial_setup(self):
        items = {"testserver.rps": {"itemid": "42", "key_": "testserver.rps",
                                    "tags": [{"tag": "owner", "value": "ops"}]}}
        graphs, triggers = [], []
        created = {}

        def call(method, params):
            if method == "host.get":
                return [{"hostid": "7", "tags": [{"tag": "team", "value": "data"}]}]
            if method == "item.get":
                if "filter" in params:
                    return [i for i in items.values() if i["key_"] in params["filter"]["key_"]]
                return list(items.values())
            if method == "item.create":
                key = params["key_"]
                self.assertNotIn(key, items)
                itemid = str(100 + len(items))
                items[key] = {"itemid": itemid, "key_": key, "tags": params.get("tags", [])}
                created[key] = params
                return {"itemids": [itemid]}
            if method == "item.update":
                self.assertEqual(params["itemid"], "42")
                items["testserver.rps"]["tags"] = params["tags"]
            elif method == "graph.get":
                return graphs
            elif method == "graph.create":
                graphs.append(params)
            elif method == "trigger.get":
                return triggers
            elif method == "trigger.create":
                for trigger in params:
                    triggers.append({**trigger, "triggerid": str(len(triggers) + 1)})
            elif method == "trigger.update":
                next(t for t in triggers if t["triggerid"] == params["triggerid"]).update(params)
            else:
                self.fail(method)

        with patch.object(setup, "call", side_effect=call):
            setup.create_stand_host("database", [], "1")
            heap = next(t for t in triggers if t["description"].endswith("рост занятой кучи JVM"))
            original = heap.copy()
            heap["recovery_expression"] = "0"
            setup.create_stand_host("database", [], "1")
            self.assertEqual(original, heap)
            self.assertEqual(triggers.count(original), 1)

        inputs = [key for key, i in items.items() if {"tag": "advisor.model", "value": "service"} in i["tags"]]
        self.assertEqual(len(inputs), 8)
        self.assertIn({"tag": "owner", "value": "ops"}, items["testserver.rps"]["tags"])
        score = items[setup.ANOMALY_KEY]
        self.assertEqual(score["tags"], [{"tag": "advisor.output", "value": "anomaly"}])
        self.assertEqual(created[setup.ANOMALY_KEY]["type"], setup.TRAPPER)
        self.assertEqual([graph["gitems"][0]["itemid"] for graph in graphs], [score["itemid"]])
        self.assertEqual([t["expression"] for t in triggers if setup.ANOMALY_KEY in t["expression"]],
                         ["min(/database/advisor.anomaly.score,#2)>4"])


if __name__ == "__main__":
    unittest.main()
