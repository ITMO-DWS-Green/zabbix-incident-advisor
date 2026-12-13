import json
import unittest
from unittest.mock import patch

import setup


class AdvisorMonitoringTest(unittest.TestCase):
    def test_installs_template_once_per_host_and_preserves_other_links(self):
        template = {"templateid": "9"}
        parents = [{"templateid": "7"}]
        hosts = [{"hostid": "1", "parentTemplates": parents}]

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

    def test_creates_host_with_url_accessible_to_zabbix(self):
        with patch.object(setup, "ensure_group", return_value="3"), \
                patch.object(setup, "ADVISOR_URL", "http://example.test:8080"), \
                patch.object(setup, "call", side_effect=[True, [{"templateid": "9"}], [], {}]) as call:
            setup.ensure_advisor_monitoring()
        call.assert_called_with("host.create", {
            "host": "incident-advisor", "groups": [{"groupid": "3"}], "templates": [{"templateid": "9"}],
            "macros": [{"macro": "{$ADVISOR.URL}", "value": "http://example.test:8080"}],
        })
