"""Проверка выбора модели и ключа без сетевых запросов."""
import os
import unittest
from unittest.mock import mock_open, patch

import check_openrouter

DOTENV = """ADVISOR_LLM_MODEL=qwen2.5:3b
ADVISOR_LLM_API_KEY=
ADVISOR_LLM_MODEL=nvidia/nemotron-3.5-lightning:free
ADVISOR_LLM_API_KEY='example=key'
# ADVISOR_LLM_MODEL=disabled
"""


@patch("os.path.exists", return_value=True)
@patch("builtins.open", new_callable=mock_open, read_data=DOTENV)
class DotenvTest(unittest.TestCase):
    def test_last_active_block_wins(self, *_):
        with patch.dict(os.environ, {}, clear=True):
            check_openrouter.load_dotenv()
            self.assertEqual(os.environ["ADVISOR_LLM_MODEL"], "nvidia/nemotron-3.5-lightning:free")
            self.assertEqual(os.environ["ADVISOR_LLM_API_KEY"], "example=key")

    def test_environment_has_priority(self, *_):
        overrides = {"ADVISOR_LLM_MODEL": "custom", "ADVISOR_LLM_API_KEY": "process-key"}
        with patch.dict(os.environ, overrides, clear=True):
            check_openrouter.load_dotenv()
            self.assertEqual(dict(os.environ), overrides)
