// Zabbix 7 (Duktape). Не отправляем произвольные комментарии и копии разбора у зависимых сервисов.
function sendPart(params, text) {
	var request = new HttpRequest();
	request.addHeader('Content-Type: application/json');
	var raw;
	try {
		raw = request.post(params.api_url + params.api_token + '/sendMessage', JSON.stringify({
			chat_id: params.api_chat_id, text: text, parse_mode: 'HTML', disable_web_page_preview: true
		}));
	} catch (error) {
		// Сетевая ошибка может содержать URL с токеном.
		throw 'Telegram: network error';
	}
	if (request.getStatus() !== 200 || !JSON.parse(raw).ok) {
		throw 'Telegram: sendMessage failed (HTTP ' + request.getStatus() + ')';
	}
}

function escapeHtml(text) {
	return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

// В шаблоне Advisor причины разделены точкой с запятой. Свободный текст LLM сохраняем.
function formatSummary(summary, source) {
	var prefix = 'Вероятный источник — ' + source + '. ';
	if (summary.indexOf(prefix) !== 0) {
		return summary;
	}
	var reasons = summary.slice(prefix.length).replace(/ Версия (\d+)\.$/, '\n\nВерсия $1.');
	return reasons.split('; ').map(function (reason) {
		return '• ' + reason
			.replace(/^Событие Zabbix (\d+) \([A-Z_]+\) в [\dT:.Z-]+: [\w.-]+: /, 'Событие №$1: ')
			.replace(/^От сервиса зависят /, 'Зависимые сервисы: ')
			.replace(/(\d{4}-\d\d-\d\d)T(\d\d:\d\d:\d\d)\.\d+Z/g, '$1 $2 UTC')
			.replace(/^В логах (\d+) записей нового шаблона: /, 'Новый шаблон в логах ($1)\n')
			.replace(/^Косвенное указание в логах ([\w.-]+): /, 'Логи $1\n');
	}).join('\n\n');
}

// Делим до HTML-экранирования, чтобы не разорвать сущность или тег.
function splitText(text, limit) {
	var parts = [];
	while (text.length > limit) {
		var end = text.lastIndexOf('\n', limit - 1) + 1;
		if (end < 2048) {
			end = text.lastIndexOf(' ', limit - 1) + 1;
		}
		if (end < 2048) {
			end = limit;
			if (/[\uD800-\uDBFF]/.test(text.charAt(end - 1))) {
				end--;
			}
		}
		parts.push(text.slice(0, end));
		text = text.slice(end);
	}
	parts.push(text);
	return parts;
}

var params = JSON.parse(value);
var match = /^\[incident-advisor\] \[delivery:[a-f0-9-]+\] \[source:([\w.-]+):(\d+)\] /.exec(params.alert_message);
if (!match || match[2] !== params.event_id || JSON.parse(params.routes)[match[1]] !== params.api_chat_id) {
	return 'Skipped';
}
var link = params.public_url + '/tr_events.php?triggerid=' + params.trigger_id + '&eventid=' + params.event_id;
var summary = formatSummary(params.alert_message.slice(match[0].length), match[1]);
var heading = 'Вероятный источник: ' + match[1];
var footer = 'Открыть проблему №' + params.event_id + ' в Zabbix';
var parts = splitText(summary, 4096 - heading.length - footer.length - 12);
parts.forEach(function (part, index) {
	var text = '<b>' + escapeHtml(heading) + '</b>';
	if (parts.length > 1) {
		text += ' · ' + (index + 1) + '/' + parts.length;
	}
	text += '\n\n' + escapeHtml(part).replace(/^(• (?:Новый шаблон в логах|Логи )[^\n]*)\n([^\n]+)/gm, '$1\n<code>$2</code>') + '\n\n<a href="' + escapeHtml(link) + '">' + footer + '</a>';
	if (index > 0) {
		Zabbix.sleep(1100);
	}
	sendPart(params, text);
});
return 'OK';
