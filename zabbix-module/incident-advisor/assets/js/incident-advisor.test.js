'use strict';

const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

// Достаточная для панели DOM-модель без сетевых запросов и внешних зависимостей.
class Node {
	constructor(tag, text = '') {
		this.tag = tag;
		this.children = [];
		this.attributes = {};
		this.listeners = {};
		this.value = '';
		this.open = false;
		this._text = text;
	}
	setAttribute(key, value) { this.attributes[key] = String(value); if (key === 'value') this.value = String(value); }
	addEventListener(key, listener) { this.listeners[key] = listener; }
	append(...nodes) { this.children.push(...nodes); }
	replaceChildren(...nodes) {
		this.children = nodes.map(node => node instanceof Node ? node : new Node('#text', String(node)));
		this._text = '';
	}
	set textContent(value) { this._text = String(value); this.children = []; }
	get textContent() { return this._text + this.children.map(node => node.textContent).join(''); }
}
const document = {
	createElement: tag => new Node(tag),
	createElementNS: (_, tag) => new Node(tag),
	createTextNode: text => new Node('#text', text),
	readyState: 'loading',
	addEventListener() {}
};
const source = fs.readFileSync(path.join(__dirname, 'incident-advisor.js'), 'utf8')
	.replace('\tfunction boot() {', '\tglobalThis.__test = {App, NoisyTriggersPage, EvaluationPanel, evaluationRatio, evaluationMetrics, evaluationByType, initTriggerPreviews, lastNight, shiftPanel};\n\tfunction boot() {');
const context = {document, Node, URLSearchParams, console};
vm.runInNewContext(source, context);
const {App, EvaluationPanel, evaluationRatio, evaluationMetrics, evaluationByType, lastNight, shiftPanel} = context.__test;

test('предпросмотр в покрытии создаёт именно показанное правило по отдельному подтверждению', async () => {
	const previewButton = new Node('button');
	previewButton.dataset = {previewItem: '17'};
	let panel;
	previewButton.after = node => { panel = node; };
	const root = {querySelectorAll: () => [previewButton]};
	const rule = {description: 'Метрика', expression: 'count(/db/metric,#3,"gt","40")=3', priority: 2};
	const request = [];
	const api = {
		get: async path => {
			assert.equal(path, '/api/coverage/items/17/trigger-preview');
			return {rule, canCreate: true, incidents: 1, week: {samples: 48, firings: 2}};
		},
		post: async (path, body) => { request.push({path, body}); return {triggerId: '51'}; }
	};
	context.__test.initTriggerPreviews(root, api);
	await previewButton.listeners.click();
	assert.match(panel.textContent, /срабатываний 2/);
	assert.ok(panel.textContent.includes(rule.expression));
	assert.equal(request.length, 0);
	const confirmation = panel.children.find(node => node.tag === 'button');
	await confirmation.listeners.click();
	assert.equal(request[0].path, '/api/coverage/items/17/create-trigger');
	assert.equal(request[0].body.confirmed, true);
	assert.equal(request[0].body.rule, rule);
	assert.match(panel.textContent, /Создан триггер #51/);
});
const flush = () => new Promise(resolve => setImmediate(resolve));
const deferred = () => {
	let resolve, reject;
	const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
	return {promise, resolve, reject};
};
const report = overrides => ({faults: 4, matched: 2, sourceCorrect: 1, sourceInTop3: 2,
	meanTimeToAnswer: null, timeToAnswerObservations: 0, baselineObservations: 1,
	baselineCorrectCount: 0, pairedAdvisorCorrectCount: 1, outsideWindowIncidentIds: null,
	rows: [], ...overrides});
const run = (id, overrides = {}) => ({id, createdAt: '2026-01-01T00:00:00Z', from: '2026-01-01T00:00:00Z',
	to: '2026-01-02T00:00:00Z', schemaVersion: 1, methodologyVersion: 'v1', scope: 'window_approximation',
	labels: [], incidents: [], report: report(), ...overrides});

test('карточка показывает влияние по карте и проблемы каждого сервиса', () => {
	const services = [
		{host: 'orders', distance: 1, problems: [{eventId: 7, triggerName: '<5xx>'}, {eventId: 8, triggerName: 'timeout'}]},
		{host: 'payments', distance: 1, problems: []},
		{host: 'gateway', distance: 2, problems: [{eventId: 9, triggerName: 'latency'}]}
	];
	const incident = {status: 'OPEN', analysisStatus: 'DONE', severity: 3, hosts: [], problems: [],
		analysis: {scope: [], suspects: [], deviations: [], logEvidence: []},
		impact: {status: 'PARTIAL', source: 'database', services}};
	const text = App.prototype.cardParts(incident).map(n => n.textContent).join(' ');
	assert.match(text, /Влияние инцидента.*database/);
	assert.match(text, /Карта неполная/);
	assert.match(text, /2 из 3/);
	assert.match(text, /orders1#7 · <5xx>#8 · timeout/);
	assert.match(text, /payments1Возможное влияние по карте/);
	assert.match(text, /gateway2#9 · latency/);
});

test('при обновлении карточки отсутствующие разделы не превращаются в текст null', () => {
	const app = Object.create(App.prototype);
	app.cardBody = new Node('div');
	app.cardBody.dataset = {};
	app.cardBody.querySelectorAll = () => [];
	app.feedback = new Node('div');
	const incident = {id: 'abc', status: 'OPEN', severity: 3, hosts: [], problems: [], problemEventId: 7,
		startedAt: '2026-12-01T10:00:00Z', impact: {status: 'NO_SERVICE_SOURCE', services: []}};
	const analysis = {suspects: [], deviations: [], logEvidence: [{host: 'orders', example: 'timeout', count: 1}]};
	const render = fields => {
		app.renderCard({...incident, ...fields});
		assert.doesNotMatch(app.cardBody.textContent, /null|undefined/);
		return app.cardBody.textContent;
	};
	assert.match(render({analysisStatus: 'PENDING'}), /Разбор в очереди/);
	assert.match(render({analysisStatus: 'RUNNING'}), /Идёт разбор.*собираю метрики/);
	const problems = [{eventId: 7, hosts: [{host: 'orders'}], startedAt: incident.startedAt, triggerName: '5xx'}];
	const done = render({analysisStatus: 'DONE', analysis, problems});
	assert.match(done, /Вывод.*Похожие инциденты.*Влияние инцидента/);
	assert.match(done, /Подбор порога триггера.*Строки логов.*timeout/);
	assert.doesNotMatch(done, /Подозреваемые|Отклонения метрик|Подробное объяснение/);
	assert.doesNotMatch(render({analysisStatus: 'RUNNING', analysis}), /Похожие инциденты/);
	assert.match(render({analysisStatus: 'FAILED', analysis, analysisError: 'сбой'}),
		/Повторный разбор не удался: сбой/);
	analysis.logEvidence[0].example = 'response=null';
	app.renderCard({...incident, analysisStatus: 'DONE', analysis});
	assert.match(app.cardBody.textContent, /response=null/);
});

test('сводка показывает счётчик ошибок только при неудачных разборах', () => {
	const app = Object.create(App.prototype);
	app.stats = new Node('div');
	app.incidents = [{status: 'OPEN', analysisStatus: 'FAILED'}];
	app.renderStats();
	assert.match(app.stats.textContent, /1с ошибкой разбора/);
	app.incidents[0].analysisStatus = 'DONE';
	app.renderStats();
	assert.doesNotMatch(app.stats.textContent, /null|с ошибкой разбора/);
	assert.match(app.stats.textContent, /1разобрано/);
});

test('карточка отличает отсутствие зависимых сервисов от недоступной оценки', () => {
	const render = status => App.prototype.impactSection({status, source: null, services: []}).textContent;
	assert.match(render('AVAILABLE'), /нет зависимых сервисов/);
	assert.match(render('NO_GRAPH'), /нет карты/);
	assert.match(render('NO_SERVICE_SOURCE'), /выбора сервиса-источника недостаточно/);
	assert.match(render('STALE_ANALYSIS'), /обновлённый разбор/);
});

test('таблица отклонений показывает единицы в обеих колонках и время относительно начала инцидента', () => {
	const startedAt = '2026-12-18T12:00:00Z';
	const deviations = [
		{host: 'database', metric: 'Запросов в секунду', expected: 19.21, actual: 0, units: 'rps',
			startedAt: '2026-12-18T11:59:55Z'},
		{host: 'gateway', metric: 'CPU', expected: 0.032, actual: 0.089, units: 'cores',
			startedAt: '2026-12-18T12:02:21Z'},
		{host: 'orders', metric: 'Очередь', expected: 0, actual: 12, units: '', startedAt},
		{host: 'database', metric: 'Задержка', expected: null, actual: 12.84, units: 'ms', startedAt: null}
	];
	const app = Object.create(App.prototype);
	const parts = app.cardParts({startedAt, status: 'OPEN', analysisStatus: 'DONE', severity: 3, hosts: [],
		analysis: {suspects: [], deviations, logEvidence: []}});
	const section = parts.find(node => node?.attributes['data-key'] === 'deviations');
	const table = section.children[1].children[0];
	const [head, body] = table.children;
	assert.equal(head.children[0].children.at(-1).textContent, 'Начало отклонения');
	const values = body.children.map(row => row.children.slice(2).map(cell => cell.textContent));
	assert.deepEqual(values, [
		['19.21 rps', '0 rps', 'за 5 с до начала инцидента'],
		['0.032 cores', '0.089 cores', 'через 2 мин 21 с после начала инцидента'],
		['0', '12', 'в начале инцидента'],
		['—', '12.84 ms', '—']
	]);
});

test('метрики показывают честные дроби, нулевые знаменатели и парный baseline', () => {
	assert.equal(evaluationRatio(0, 0), '0 / 0 (недоступно)');
	assert.equal(evaluationRatio(null, 4), '— / 4 (недоступно)');
	assert.equal(evaluationRatio(1, 4), '1 / 4 (25%)');
	const metrics = Object.fromEntries(evaluationMetrics(report()));
	assert.equal(metrics['Источник на 1-м месте / все сбои'], '1 / 4 (25%)');
	assert.equal(metrics['Источник на 1-м месте / сопоставленные'], '1 / 2 (50%)');
	assert.equal(metrics['Baseline, верно / парные наблюдения'], '0 / 1 (0%)');
	assert.equal(metrics['Advisor, верно / те же пары'], '1 / 1 (100%)');
	assert.equal(metrics['Инциденты вне окон сбоев'], '—');
});

test('сводка по типам учитывает все сбои и парный baseline только для сопоставленных', () => {
	const rows = [
		{type: 'LATENCY', matchStatus: 'MATCHED', rankOfExpected: 1, baselineCorrect: false},
		{type: 'LATENCY', matchStatus: 'MATCHED', rankOfExpected: 3, baselineCorrect: true},
		{type: 'LATENCY', matchStatus: 'AMBIGUOUS', rankOfExpected: 1, baselineCorrect: true},
		{type: 'ERRORS', matchStatus: 'NO_INCIDENT'},
		{type: null, matchStatus: 'NO_ANALYSIS'}
	];
	const groups = Array.from(evaluationByType(rows), row => Array.from(row));
	assert.deepEqual(groups, [
		['LATENCY', '3', '2 / 3 (66.67%)', '1 / 3 (33.33%)', '2 / 3 (66.67%)', '1 / 2 (50%)', '1 / 2 (50%)'],
		['ERRORS', '1', '0 / 1 (0%)', '0 / 1 (0%)', '0 / 1 (0%)', '0 / 0 (недоступно)', '0 / 0 (недоступно)'],
		['—', '1', '0 / 1 (0%)', '0 / 1 (0%)', '0 / 1 (0%)', '0 / 0 (недоступно)', '0 / 0 (недоступно)']
	]);
	const panel = new EvaluationPanel({});
	assert.match(panel.runDetails('A', run('a', {report: report({rows})})).textContent, /По типам сбоев/);
});

test('недельный отчёт показывает долю по всем оценённым разборам и пустую неделю не выдумывает', async () => {
	let weeks = [];
	const calls = [];
	const panel = new EvaluationPanel({get: async url => { calls.push(url); return weeks; }}).weeklyFeedbackPanel();
	assert.equal(calls.length, 0);
	panel.open = true;
	panel.listeners.toggle();
	await flush();
	assert.match(panel.textContent, /Оценок инженеров пока нет/);
	weeks = [{week: '2026-03-02', correct: 1, total: 3}];
	panel.listeners.toggle();
	await flush();
	assert.equal(calls.at(-1), '/api/evaluation/feedback/weekly');
	assert.match(panel.textContent, /2026-03-02.*1 \/ 3 \(33.33%\)/);
});

test('форма предлагает сервисы именно открытого разбора и отправляет выбранный источник', async () => {
	const sent = [];
	const app = Object.create(App.prototype);
	app.api = {post: async (url, body) => sent.push({url, body})};
	app.toast = () => {};
	app.loadCard = () => {};
	const form = app.feedbackForm('chosen', {analyzedAt: '2026-03-02T12:00:00Z', scope: ['db', 'orders', 'db']});
	const [, choice, row] = form.children;
	const select = row.children[1];
	assert.equal(select.tag, 'select');
	assert.deepEqual(Array.from(select.children, n => n.attributes.value), ['', 'db', 'orders']);
	choice.querySelectorAll = () => [];
	choice.children[1].listeners.click();
	select.value = 'db';
	await form.listeners.submit({preventDefault() {}});
	assert.equal(sent[0].url, '/api/incidents/chosen/feedback');
	assert.equal(sent[0].body.actualSource, 'db');
	assert.equal(sent[0].body.analyzedAt, '2026-03-02T12:00:00Z');
	choice.children[1].listeners.click();
	select.value = 'orders';
	choice.children[0].listeners.click();
	await form.listeners.submit({preventDefault() {}});
	assert.equal(sent[1].body.actualSource, null);
});

test('ленивая загрузка, пагинация и устаревшие ответы списка', async () => {
	const calls = [];
	const api = {get(url) { const d = deferred(); calls.push({url, ...d}); return d.promise; }};
	const panel = new EvaluationPanel(api);
	assert.equal(calls.length, 0);
	panel.panel.open = true;
	panel.panel.listeners.toggle();
	assert.equal(calls[0].url, '/api/evaluation/runs?limit=50&offset=0');
	calls[0].resolve(Array.from({length: 50}, (_, i) => ({id: String(i)})));
	await flush();
	assert.equal(panel.next.disabled, false);
	panel.next.listeners.click();
	assert.equal(calls[1].url, '/api/evaluation/runs?limit=50&offset=50');
	panel.refresh.listeners.click();
	calls[2].resolve([{id: 'new'}]);
	await flush();
	calls[1].resolve([{id: 'stale'}]);
	await flush();
	assert.equal(panel.summaries[0].id, 'new');
	assert.equal(panel.offset, 0);
});

test('выбор A/B защищён от старых ответов, показывает различия и безопасный текст', async () => {
	const calls = [];
	const panel = new EvaluationPanel({get(url) { const d = deferred(); calls.push({url, ...d}); return d.promise; }});
	const first = panel.select('A', 'old');
	const second = panel.select('A', 'new');
	calls[1].resolve(run('new', {report: report({rows: [{faultId: '<img onerror=alert(1)>', matchStatus: 'NO_INCIDENT'}]})}));
	await second;
	calls[0].resolve(run('old'));
	await first;
	assert.equal(panel.runs.A.id, 'new');
	assert.match(panel.results.textContent, /<img onerror=alert\(1\)>/);
	assert.equal(panel.results.textContent.includes('old'), false);
	const compare = panel.select('B', 'other');
	calls[2].resolve(run('new'));
	calls[3].resolve(run('other', {methodologyVersion: 'v2', labels: [{faultId: 'x'}]}));
	await compare;
	assert.match(panel.results.textContent, /Версии, область или окна снимков различаются/);
	assert.match(panel.results.textContent, /Состав сохранённых входов различается/);
	assert.match(panel.results.textContent, /Сравнение A \/ B/);
});

test('панель точности видна только пользователям с правами администратора', () => {
	const makeApp = canManageRetention => {
		const root = new Node('div');
		root.dataset = {csrf: '', canWrite: '1', canManageRetention};
		context.location = {hash: ''};
		document.createDocumentFragment = () => new Node('#fragment');
		new App(root);
		return root.textContent;
	};
	assert.match(makeApp('1'), /Точность/);
	assert.doesNotMatch(makeApp('0'), /Точность/);
});

test('рейтинг только читает, применяет ровно показанный вариант после подтверждения', async () => {
	const root = new Node('div');
	const suggestion = {kind: 'RECOVERY', before: 'last(/h/k)>10', after: 'last(/h/k)<=9'};
	const row = {triggerId: '42', name: 'Высокая нагрузка', firings: 6, closed: 5, meanSeconds: 30,
		shortRecoveries: 3, shortShare: 0.5, canApply: true, suggestions: [suggestion]};
	const calls = [], writes = [], pending = deferred();
	const page = new context.__test.NoisyTriggersPage(root, {
		get: async url => { calls.push(url); return {shortMinutes: 5, minShortRecoveries: 3, rows: [row]}; },
		post: (path, body) => { writes.push({path, body}); return pending.promise; }
	});
	const buttons = node => [node, ...node.children.flatMap(buttons)].filter(n => n.tag === 'button');
	await page.load();
	assert.deepEqual(calls, ['/api/noisy-triggers?shortMinutes=5']);
	assert.match(page.results.textContent, /3 из 6 \(50%\)/);
	assert.equal(buttons(page.proposals({...row, canApply: false}, 5)).length, 0);
	const apply = buttons(page.results)[0].listeners.click;
	context.window = {confirm: () => false};
	await apply();
	assert.equal(writes.length, 0);
	context.window.confirm = prompt => prompt.includes(suggestion.before) && prompt.includes(suggestion.after);
	const applying = apply();
	await apply();
	assert.equal(writes.length, 1);
	assert.equal(writes[0].path, '/api/noisy-triggers/42/apply');
	assert.equal(writes[0].body.confirmed, true);
	assert.equal(writes[0].body.suggestion, suggestion);
	pending.resolve();
	await applying;
	assert.match(page.status.textContent, /#42 обновлён/);
});

test('ошибки не раскрывают ответ сервера, выбор сохраняется при пагинации', async () => {
	const panel = new EvaluationPanel({get: async () => { throw new Error('SECRET_TOKEN'); }});
	await panel.loadPage(0);
	assert.match(panel.status.textContent, /Не удалось/);
	assert.doesNotMatch(panel.status.textContent, /SECRET_TOKEN/);
	await panel.select('A', 'chosen');
	assert.match(panel.results.textContent, /не загрузился/);
	assert.doesNotMatch(panel.results.textContent, /SECRET_TOKEN/);
	assert.equal(panel.selects.A.value, 'chosen');
	panel.summaries = [{id: 'other'}];
	panel.renderControls();
	assert.equal(panel.selects.A.value, 'chosen');
});

test('похожие инциденты загружаются при раскрытии и ведут к карточке с исходом', async () => {
	const app = Object.create(App.prototype);
	const calls = [];
	app.api = {get: async url => {
		calls.push(url);
		return [{id: 'older', triggerName: '5xx', startedAt: '2026-05-01', resolvedAt: '2026-05-02',
			summary: 'Отказы database', sameSource: true, commonMetrics: 2, commonLogPatterns: 1,
			comments: [{message: '<pool restored>'}], feedback: [{verdict: 'WRONG', actualSource: 'orders'}]}];
	}};
	const incident = {id: 'new', revision: 1, analysis: {analyzedAt: '2026-06-01'}};
	const panel = app.similarSection(incident);
	assert.deepEqual(calls, []);
	panel.open = true;
	panel.listeners.toggle();
	await flush();
	const body = panel.children[1];
	assert.equal(body.children[0].children[0].attributes.href, '#incident=older');
	assert.match(body.textContent, /Восстановлен/);
	assert.match(body.textContent, /источник: orders/);
	assert.match(body.textContent, /Комментарий Zabbix: <pool restored>/);
	assert.equal(app.similarSection(incident), panel);
	assert.deepEqual(calls, ['/api/incidents/new/similar']);
});

test('закрытая карточка скачивает свой Markdown, при ошибке файл не создаётся', async () => {
	const app = Object.create(App.prototype);
	const calls = [], downloads = [], errors = [], blobs = [];
	app.api = {get: async url => { calls.push(url); return {markdown: '# Черновик\n'}; }};
	app.toast = msg => errors.push(msg);
	const d = {id: 'abc', status: 'OPEN', analysisStatus: 'PENDING', severity: 3, hosts: [],
		problemEventId: 7, startedAt: '2026-12-01T10:00:00Z'};
	const button = node => node.tag === 'button' && node.textContent === 'Скачать пост-мортем'
		? node : node.children.map(button).find(Boolean);
	assert.equal(app.cardParts(d).map(button).find(Boolean), undefined);
	d.status = 'RESOLVED';
	d.resolvedAt = '2026-12-01T10:02:00Z';
	const download = app.cardParts(d).map(button).find(Boolean);
	assert.ok(download);
	const revoked = [];
	context.Blob = Blob;
	context.URL = {createObjectURL(blob) { blobs.push(blob); return 'blob:test'; }, revokeObjectURL: url => revoked.push(url)};
	context.setTimeout = cb => cb();
	document.body = {append(link) {
		link.click = () => downloads.push(link.attributes);
		link.remove = () => {};
	}};
	await download.listeners.click({currentTarget: download});
	assert.deepEqual(calls, ['/api/incidents/abc/postmortem']);
	assert.equal(downloads[0].download, 'postmortem-abc.md');
	assert.equal(downloads[0].href, 'blob:test');
	assert.equal(await blobs[0].text(), '# Черновик\n');
	assert.equal(blobs[0].type, 'text/markdown;charset=utf-8');
	assert.deepEqual(revoked, ['blob:test']);
	app.api.get = async () => { throw new Error('Нет доступа'); };
	await download.listeners.click({currentTarget: download});
	assert.equal(downloads.length, 1);
	assert.match(errors[0], /Нет доступа/);
	assert.equal(download.disabled, false);
});

test('последняя завершённая ночь меняется ровно в 08:00 по местному времени', () => {
	const span = now => Array.from(lastNight(now), d => [d.getMonth(), d.getDate(), d.getHours()]);
	assert.deepEqual(span(new Date(2026, 11, 1, 7, 59)), [[10, 29, 20], [10, 30, 8]]);
	assert.deepEqual(span(new Date(2026, 11, 1, 8)), [[10, 30, 20], [11, 1, 8]]);
});

test('сводка загружается по открытию, смена периода отменяет старый результат', async () => {
	const calls = [];
	const panel = shiftPanel({get(url) { const call = deferred(); calls.push({url, ...call}); return call.promise; }});
	const [, body] = panel.children;
	const [, form, output] = body.children;
	assert.equal(calls.length, 0);
	panel.open = true;
	panel.listeners.toggle();
	assert.match(calls[0].url, /^\/api\/shift-summary\?from=\d+&to=\d+$/);
	form.listeners.input();
	form.listeners.submit({preventDefault() {}});
	const empty = {total: 0, examples: []};
	calls[1].resolve({started: empty, resolved: empty, open: {total: 3, examples: ['Канал А', 'Канал Б']},
		analyses: {total: 1, examples: [{incidentId: 'abc', title: 'Каскад', summary: '<ошибка>'}]}});
	await flush();
	calls[0].reject(new Error('старый запрос'));
	await flush();
	assert.match(output.textContent, /Остались открытыми к концу смены — 3/);
	assert.match(output.textContent, /Закрылись за смену — 0/);
	assert.match(output.textContent, /<ошибка>/);
	assert.equal(output.children.at(-1).children[0].attributes.href, '#incident=abc');
	form.listeners.submit({preventDefault() {}});
	calls[2].reject(new Error('Zabbix недоступен'));
	await flush();
	assert.match(output.textContent, /Не удалось загрузить сводку.*Zabbix недоступен/);
});

test('подбор порога показывает конкретный эпизод и запрашивает подтверждение перед записью', async () => {
	const calls = [];
	const api = {get: async path => {
		calls.push(path);
		return {version: 'v1', proposal: {triggerId: '44', name: 'Latency', host: 'db', metric: 'latency',
			currentExpression: 'avg(/db/latency,1m)>100', proposedExpression: 'avg(/db/latency,1m)>25',
			estimate: {threshold: '25', normalMin: 10, normalMax: 10, normalSamples: 60, incidents: [
				{eventId: '9007199254740993', incidentId: 'case-1', gainSeconds: 30, valueAtAlarm: 110,
					valueAtProposedAlarm: 40, firedAt: '2026-01-01T10:01:00Z', proposedAt: '2026-01-01T10:00:30Z'}]}}};
	}, post: async (path, body) => calls.push([path, body.version, body.confirmed])};
	const app = Object.assign(Object.create(App.prototype), {api, root: {dataset: {canTuneTriggers: '1'}}});
	const panel = app.thresholdPanel({problems: [{eventIdText: '9007199254740993', triggerName: 'Latency'}]});
	const all = (node, tag) => [node, ...node.children.flatMap(n => all(n, tag))].filter(n => n.tag === tag);
	// The browser selects the first option by default.
	all(panel, 'select')[0].value = '9007199254740993';
	await all(panel, 'button')[0].listeners.click();
	assert.equal(calls.length, 1);
	assert.equal(calls[0], '/api/trigger-tuning/events/9007199254740993');
	assert.equal(all(panel, 'a')[0].attributes.href, '#incident=case-1');
	assert.match(panel.textContent, /30 с/);
	const apply = all(panel, 'button')[1];
	context.window = {confirm: () => false};
	await apply.listeners.click();
	assert.equal(calls.length, 1);
	context.window.confirm = () => true;
	await apply.listeners.click();
	assert.deepEqual(calls[1], ['/api/trigger-tuning/44/apply', 'v1', true]);
	assert.equal(apply.disabled, true);
});
