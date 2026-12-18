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
