const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const webhook = new Function('value', 'HttpRequest', 'Zabbix',
    fs.readFileSync(__dirname + '/notification.js', 'utf8') +
    fs.readFileSync(__dirname + '/telegram_webhook.js', 'utf8'));

const marker = '[incident-advisor] [delivery:1234-abcd] [source:database:42] ';
function run(overrides, status = 200) {
    const sent = [];
    class Request {
        addHeader() {}
        post(url, body) {
            assert.equal(url, 'http://telegram-stub:8080/botfake/sendMessage');
            sent.push(JSON.parse(body));
            return '{"ok":true}';
        }
        getStatus() { return status; }
    }
    webhook(JSON.stringify({
        api_url: 'http://telegram-stub:8080/bot', api_token: 'fake', api_chat_id: '-1004',
        routes: JSON.stringify({database: '-1004'}), event_id: '42', trigger_id: '17',
        public_url: 'https://monitor.example', alert_message: marker + 'HTTP 500', ...overrides
    }), Request, {sleep() {}});
    return sent;
}

test('Только выбранное событие и группа источника', () => {
    assert.deepEqual(run({event_id: '41'}), []);
    assert.deepEqual(run({api_chat_id: '-1003'}), []);
    assert.deepEqual(run({alert_message: 'Комментарий оператора'}), []);
    const sent = run({});
    assert.equal(sent.length, 1);
    assert.equal(sent[0].chat_id, '-1004');
    assert.equal(sent[0].parse_mode, 'HTML');
    assert.equal(sent[0].text, '<b>Вероятный источник: database</b>\n\nHTTP 500\n\n' +
        '<a href="https://monitor.example/tr_events.php?triggerid=17&amp;eventid=42">Открыть проблему №42 в Zabbix</a>');
});

test('Границы Telegram, переносы строк и суррогатные пары', () => {
    const limit = 4096 - 'Вероятный источник: databaseОткрыть проблему №42 в Zabbix'.length - 12;
    for (const body of ['я'.repeat(limit), 'я'.repeat(limit - 1) + '🔥'.repeat(3000),
                        'Доказательство <500> & 503\n'.repeat(400)]) {
        const sent = run({alert_message: marker + body});
        assert.equal(sent.length === 1, body.length <= limit);
        const parts = sent.map(m => m.text.slice(m.text.indexOf('\n\n') + 2, m.text.lastIndexOf('\n\n<a ')));
        assert.equal(parts.join(''), body.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;'));
        assert.ok(parts.every(part => !/[\uD800-\uDBFF]$/.test(part)));
        assert.ok(sent.every(m => m.chat_id === '-1004' &&
            m.text.replace(/<[^>]+>/g, '').replace(/&\w+;/g, '_').length <= 4096));
    }
});

test('Шаблон разбивается на факты, строки логов экранируются', () => {
    const [message] = run({alert_message: marker + 'Вероятный источник — database. 5xx; В логах 2 записей нового шаблона: <N> & timeout'});
    assert.match(message.text, /• 5xx\n\n• Новый шаблон в логах \(2\)\n<code>&lt;N&gt; &amp; timeout<\/code>/);
});

test('Отказ Bot API не считается успешной доставкой', () => {
    assert.throws(() => run({}, 403), /HTTP 403/);
});
