import json
import unittest
from unittest.mock import patch

import setup


class AdvisorMonitoringTest(unittest.TestCase):
    def test_installs_template_once_per_host_and_preserves_other_links(self):
        template = {"templateid": "9"}
        parents = [{"templateid": "7"}]
        hosts = [{"hostid": "1", "parentTemplates": parents,
                  "macros": [{"macro": "{$ADVISOR.URL}", "value": "https://custom.example.test"}]}]

        def call(method, params):
            if method == "configuration.import":
                exported = json.loads(params["source"])["zabbix_export"]
                self.assertEqual(exported["templates"][0]["template"], "Incident Advisor by HTTP")
            elif method == "template.get":
                return [template]
            elif method == "host.get":
                return hosts
            elif method == "host.massadd":
                self.assertEqual(params["hosts"], [{"hostid": "1"}])
                parents.extend(params["templates"])
            else:
                self.fail(method)

        with patch.object(setup, "call", side_effect=call):
            setup.ensure_advisor_monitoring()
            setup.ensure_advisor_monitoring()
        self.assertEqual(parents, [{"templateid": "7"}, template])

    def test_adds_missing_url_to_existing_host_even_with_template_already_linked(self):
        template = {"templateid": "9"}
        for linked in (False, True):
            with self.subTest(linked=linked):
                host = {"hostid": "1", "parentTemplates": [template] if linked else [],
                        "macros": [{"macro": "{$OTHER}"}]}
                responses = [True, [template], [host], {}] + ([] if linked else [{}])
                with patch.object(setup, "ADVISOR_URL", "https://monitor.example.test"), \
                        patch.object(setup, "call", side_effect=responses) as call:
                    setup.ensure_advisor_monitoring()
                call.assert_any_call("usermacro.create", {
                    "hostid": "1", "macro": "{$ADVISOR.URL}", "value": "https://monitor.example.test",
                })

    def test_creates_host_with_url_accessible_to_zabbix(self):
        with patch.object(setup, "ensure_group", return_value="3"), \
                patch.object(setup, "ADVISOR_URL", "http://example.test:8080"), \
                patch.object(setup, "call", side_effect=[True, [{"templateid": "9"}], [], {}]) as call:
            setup.ensure_advisor_monitoring()
        call.assert_called_with("host.create", {
            "host": "incident-advisor", "groups": [{"groupid": "3"}], "templates": [{"templateid": "9"}],
            "macros": [{"macro": "{$ADVISOR.URL}", "value": "http://example.test:8080"}],
        })
