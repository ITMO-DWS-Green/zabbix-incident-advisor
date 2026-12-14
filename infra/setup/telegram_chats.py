"""Список групп отдельного бота стенда. Без подтверждения обновлений и вывода токена."""
import json
import os
import sys
import urllib.error
import urllib.request


def main():
    token = os.environ.get("TELEGRAM_BOT_TOKEN", "").strip()
    if not token:
        sys.exit("Укажите TELEGRAM_BOT_TOKEN в .env")
    try:
        with urllib.request.urlopen(f"https://api.telegram.org/bot{token}/getUpdates", timeout=15) as response:
            updates = json.load(response)["result"]
    except urllib.error.HTTPError as error:
        sys.exit(f"Telegram HTTP {error.code}. Проверьте токен и отсутствие другого получателя обновлений.")
    except (OSError, ValueError, KeyError):
        sys.exit("Не удалось получить обновления Telegram")
    groups = {}
    for update in updates:
        for key in ("message", "my_chat_member"):
            chat = update.get(key, {}).get("chat", {})
            if chat.get("type") in ("group", "supergroup"):
                groups[chat["id"]] = chat["title"]
    for chat_id, title in groups.items():
        print(chat_id, title)
    if not groups:
        sys.exit("Отправьте /start@имя_бота в каждой группе и повторите запрос")


if __name__ == "__main__":
    main()
