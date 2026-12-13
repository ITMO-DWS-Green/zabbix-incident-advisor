// Bot API VK Teams принимает параметры sendText в строке запроса.
// Ограничиваем размер уже закодированного URL, включая кириллицу и ссылку.
var endpoint = params.api_url + '/messages/sendText?token=' + encodeURIComponent(params.api_token)
	+ '&chatId=' + encodeURIComponent(params.api_chat_id) + '&text=';
var parts = splitText(summary, 4000);
for (var i = 0; i < parts.length; i++) {
	var text = heading + '\n\n' + parts[i] + '\n\n' + link;
	var url = endpoint + encodeURIComponent(text);
	if (url.length > 7500 || text.length > 4096) {
		var end = Math.floor(parts[i].length / 2);
		if (/[\uD800-\uDBFF]/.test(parts[i].charAt(end - 1))) {
			end--;
		}
		if (!end) {
			throw 'VK Teams: URL too long';
		}
		parts.splice(i, 1, parts[i].slice(0, end), parts[i].slice(end));
		i--;
		continue;
	}
	var request = new HttpRequest();
	var response;
	try {
		response = JSON.parse(request.get(url));
	} catch (error) {
		// Не выводим URL, токен и содержимое ответа.
		throw 'VK Teams: network error or invalid JSON';
	}
	if (request.getStatus() !== 200 || !response || response.ok !== true) {
		throw 'VK Teams: sendText failed (HTTP ' + request.getStatus() + ')';
	}
}
return 'OK';
