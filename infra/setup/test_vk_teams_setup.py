import os
import unittest
from unittest.mock import patch

import setup


@patch.multiple(setup, VK_STUB=False, VK_TOKEN="fake", VK_URL="https://teams.example/bot/v1")
class VkTeamsSetupTest(unittest.TestCase):
    def test_groups(self):
        base = "platform:a@chat.agent,orders:b@chat.agent,payments:c@chat.agent"
        for suffix in ("", ",data:a@chat.agent", ",data:user@example.org", ",data:d@chat.agent,data:e@chat.agent"):
            with self.subTest(suffix=suffix), patch.dict(os.environ, VK_TEAMS_CHAT_IDS=base + suffix):
                with self.assertRaises(ValueError):
                    setup.vk_chats()
        with patch.dict(os.environ, VK_TEAMS_CHAT_IDS=base + ",data:d@chat.agent"):
            self.assertEqual(setup.vk_chats()["data"], "d@chat.agent")

    def test_stub_ignores_real_chats(self):
        with patch.object(setup, "VK_STUB", True), patch.dict(os.environ, VK_TEAMS_CHAT_IDS="data:real@chat.agent"):
            self.assertEqual(setup.vk_chats()["data"], "data@chat.agent")

    def test_access(self):
        with patch.multiple(setup, STUB=True, PUBLIC_URL="http://monitor.example"):
            with self.assertRaises(ValueError):
                setup.validate_notification_access()
        with patch.object(setup, "VK_URL", "http://teams.example"):
            with self.assertRaisesRegex(ValueError, "VK_TEAMS_API_URL"):
                setup.vk_chats()
