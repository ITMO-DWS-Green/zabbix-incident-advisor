const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const webhook = new Function('value', 'HttpRequest',
    fs.readFileSync(__dirname + '/notification.js', 'utf8') +
    fs.readFileSync(__dirname + '/vk_teams_webhook.js', 'utf8'));

const marker = '[incident-advisor] [delivery:1234-abcd] [source:database:42] ';
function run(overrides, reply = '{"ok":true}', status = 200) {
    const sent = [];
    class Request {
        get(url) {
            sent.push(new URL(url));
            if (reply === null) throw new Error(url);
            return reply;
        }
        getStatus() { return status; }
    }
    webhook(JSON.stringify({
        api_url: 'https://teams.example/bot/v1', api_token: 'secret+&', api_chat_id: 'data@chat.agent',
        routes: JSON.stringify({database: 'data@chat.agent'}), event_id: '42', trigger_id: '17',
        public_url: 'https://monitor.example', alert_message: marker + 'HTTP 500', ...overrides
    }), Request);
    return sent;
}

test('VK Teams получает только разбор проблемы источника', () => {
    assert.deepEqual(run({event_id: '41'}), []);
    assert.deepEqual(run({api_chat_id: 'orders@chat.agent'}), []);
    assert.deepEqual(run({alert_message: 'Комментарий оператора'}), []);
    const sent = run({});
    assert.equal(sent.length, 1);
    assert.equal(sent[0].pathname, '/bot/v1/messages/sendText');
    assert.equal(sent[0].searchParams.get('token'), 'secret+&');
    assert.equal(sent[0].searchParams.get('chatId'), 'data@chat.agent');
    assert.equal(sent[0].searchParams.get('text'), 'Вероятный источник: database\n\nHTTP 500\n\n' +
        'https://monitor.example/tr_events.php?triggerid=17&eventid=42');
});

test('Части сохраняют текст и укладываются в ограничение URL', () => {
    const body = 'я🔥&+%\n'.repeat(600);
    const sent = run({alert_message: marker + body});
    assert.ok(sent.length > 1 && sent.every(url => url.href.length <= 7500));
    const parts = sent.map(url => {
        const text = url.searchParams.get('text');
        return text.slice(text.indexOf('\n\n') + 2, text.lastIndexOf('\n\n'));
    });
    assert.equal(parts.join(''), body);
});

test('Ошибки VK Teams не раскрывают токен', () => {
    for (const reply of ['{"ok":false}', 'secret', null]) {
        assert.throws(() => run({}, reply), error => /^VK Teams:/.test(error) && !String(error).includes('secret'));
    }
    assert.throws(() => run({}, '{"ok":true}', 503), /HTTP 503/);
});
