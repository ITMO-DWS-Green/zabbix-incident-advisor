import os
import unittest
from unittest.mock import patch

import setup


class TelegramSetupTest(unittest.TestCase):
    @patch.object(setup, "call")
    def test_pause_symptoms_on_create_and_upgrade(self, rpc):
        for existing, method in [([], "action.create"), ([{"actionid": "5", "pause_symptoms": "0"}], "action.update"),
                                 ([{"actionid": "5", "pause_symptoms": "1"}], "action.get")]:
            rpc.return_value = existing
            setup.ensure_notification_action("data", "3", "4")
            name, params = rpc.call_args.args
            self.assertEqual(name, method)
            if method != "action.get":
                self.assertEqual(params["pause_symptoms"], 1)

    @patch.object(setup, "STUB", True)
    def test_stub_ignores_real_chat_ids(self):
        with patch.dict(os.environ, TELEGRAM_CHAT_IDS="data:-9876"):
            self.assertEqual(setup.parse_chat_ids()["data"], "-1004")

    @patch.object(setup, "STUB", False)
    @patch.object(setup, "TELEGRAM_TOKEN", "fake")
    @patch.object(setup, "TELEGRAM_API_URL", "https://api.telegram.org/bot")
    def test_only_distinct_groups_in_live_mode(self):
        base = "platform:-1,orders:-2,payments:-3"
        for suffix in ("", ",data:-1", ",data:4", ",data:-4,data:-5", ",other:-4"):
            with self.subTest(suffix=suffix), patch.dict(os.environ, TELEGRAM_CHAT_IDS=base + suffix):
                with self.assertRaises(ValueError):
                    setup.parse_chat_ids()
        with patch.dict(os.environ, TELEGRAM_CHAT_IDS=base + ",data:-4"):
            self.assertEqual(setup.parse_chat_ids()["data"], "-4")

    @patch.object(setup, "STUB", False)
    @patch.object(setup, "TELEGRAM_TOKEN", "fake")
    @patch.object(setup, "wait_for_api")
    def test_remote_access_checked_before_setup(self, wait):
        for url, password in (("http://monitor.example", "changed"),
                              ("https://monitor.example", "zabbix"),
                              ("https://user:secret@monitor.example", "changed")):
            with self.subTest(url=url), patch.multiple(setup, PUBLIC_URL=url, PASSWORD=password):
                with self.assertRaises(ValueError):
                    setup.main()
        wait.assert_not_called()
        with patch.multiple(setup, PUBLIC_URL="https://monitor.example/zabbix", PASSWORD="changed"):
            setup.validate_telegram_access()
        with patch.multiple(setup, PUBLIC_URL="http://localhost:8070", PASSWORD="zabbix"):
            setup.validate_telegram_access()

    @patch.object(setup, "call")
    def test_existing_team_moves_to_new_chat(self, call):
        call.return_value = [{"userid": "7"}]
        setup.ensure_team_user("data", "-123", "4", "5", "6")
        method, params = call.call_args.args
        self.assertEqual(method, "user.update")
        self.assertEqual(params["medias"][0]["sendto"], ["-123"])
