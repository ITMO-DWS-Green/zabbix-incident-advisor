/*
 * Интерфейс модуля Incident advisor. Без сборки и зависимостей — обычный JS.
 * Данные идут через прокси-действия модуля в Java-сервис:
 *   GET  zabbix.php?action=incidentadvisor.api.get&path=/api/...
 *   POST zabbix.php?action=incidentadvisor.api.post  (path, body, _csrf_token)
 *
 * Автообновление не мешает работать: список и карточка перерисовываются, только если данные изменились;
 * раскрытые блоки и прокрутка сохраняются, форма оценки не перерисовывается вовсе — набранный текст
 * не пропадает. На скрытой вкладке опрос не идёт.
 */
(function () {
	'use strict';

	const SEVERITY = ['Не классифицировано', 'Информация', 'Предупреждение', 'Средняя', 'Высокая', 'Чрезвычайная'];
	const POLL_MS = 10000;
	const STATUS = {OPEN: ['Открыт', 'bad'], RESOLVED: ['Закрыт', 'ok']};
	const ANALYSIS = {
		PENDING: ['В очереди', 'muted'], RUNNING: ['Идёт разбор', 'info'],
		DONE: ['Разобран', 'ok'], FAILED: ['Ошибка разбора', 'bad']
	};
	const FILTERS = [['all', 'Все'], ['OPEN', 'Открытые'], ['RESOLVED', 'Закрытые']];
	const SVG_NS = 'http://www.w3.org/2000/svg';

	// ---------- помощники ----------

	function el(tag, attrs, ...children) {
		const node = document.createElement(tag);
		Object.entries(attrs || {}).forEach(([k, v]) => {
			if (v === null || v === undefined || v === false) return;
			if (k === 'class') node.className = v;
			else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
			else node.setAttribute(k, v === true ? '' : v);
		});
		children.flat(Infinity).forEach(c => {
			if (c === null || c === undefined || c === false || c === '') return;
			node.append(c instanceof Node ? c : document.createTextNode(String(c)));
		});
		return node;
	}

	function svg(tag, attrs, text) {
		const node = document.createElementNS(SVG_NS, tag);
		Object.entries(attrs || {}).forEach(([k, v]) => node.setAttribute(k, v));
		if (text !== undefined) node.textContent = text;
		return node;
	}

	const ms = iso => iso ? new Date(iso).getTime() : null;

	function fmtTime(iso) {
		if (!iso) return '—';
		const d = new Date(iso), now = new Date();
		const time = d.toLocaleTimeString([], {hour: '2-digit', minute: '2-digit', second: '2-digit'});
		return d.toDateString() === now.toDateString()
			? time
			: d.toLocaleDateString([], {day: '2-digit', month: '2-digit'}) + ' ' + time;
	}

	function fmtSpan(millis) {
		const s = Math.round(Math.abs(millis) / 1000);
		if (s < 60) return `${s} с`;
		const m = Math.floor(s / 60);
		if (m < 60) return s % 60 ? `${m} мин ${s % 60} с` : `${m} мин`;
		const h = Math.floor(m / 60);
		if (h < 24) return m % 60 ? `${h} ч ${m % 60} мин` : `${h} ч`;
		return `${Math.floor(h / 24)} д ${h % 24} ч`;
	}

	function fmtAgo(iso) {
		if (!iso) return '';
		const diff = Date.now() - ms(iso);
		return diff < 10000 ? 'только что' : fmtSpan(diff) + ' назад';
	}

	/** Смещение от начала инцидента: «−2 мин», «+15 с», «в начале». */
	function fmtOffset(millis) {
		if (Math.abs(millis) < 1000) return 'в начале';
		return (millis < 0 ? '−' : '+') + fmtSpan(millis);
	}

	function fmtNumber(v) {
		if (v === null || v === undefined || Number.isNaN(v)) return '—';
		const a = Math.abs(v);
		if (a >= 1000) return Math.round(v).toLocaleString();
		if (a >= 100) return String(Math.round(v));
		if (a >= 1) return Number(v).toFixed(2).replace(/\.?0+$/, '');
		return Number(v).toFixed(3).replace(/\.?0+$/, '') || '0';
	}

	function metricValue(value, units, actual = false) {
		const number = fmtNumber(value);
		return el('span', {class: actual ? 'ia-metric-value ia-metric-actual' : 'ia-metric-value'},
			number, units && number !== '—' ? ' ' + units : '');
	}

	function deviationStart(incidentStart, startedAt) {
		if (!incidentStart || !startedAt) return '—';
		const delta = ms(startedAt) - ms(incidentStart);
		const text = Math.abs(delta) < 1000 ? 'в начале инцидента'
			: delta < 0 ? `за ${fmtSpan(delta)} до начала инцидента`
			: `через ${fmtSpan(delta)} после начала инцидента`;
		return el('span', {title: fmtTime(startedAt)}, text);
	}

	const pill = (text, tone, title) => el('span', {class: `ia-pill ia-pill-${tone}`, title}, text);
	const sevPill = s => el('span', {class: `ia-sev ia-sev-${s}`}, SEVERITY[s] || s);
	const hostChip = h => el('span', {class: 'ia-chip', title: h.name && h.name !== h.host ? h.name : null}, h.host);
	/** Относительное время, которое обновляется само без перерисовки. */
	const ago = iso => el('span', {class: 'ia-ago', 'data-ts': iso, title: iso ? new Date(iso).toLocaleString() : null},
		fmtAgo(iso));

	/** Длительность: у открытого инцидента идёт сама, без перерисовки. */
	const duration = (fromIso, toIso) => toIso
		? el('span', {}, fmtSpan(ms(toIso) - ms(fromIso)))
		: el('span', {class: 'ia-dur', 'data-from': fromIso}, fmtSpan(Date.now() - ms(fromIso)));

	// ---------- API ----------

	class Api {
		constructor(csrf) {
			this.csrf = csrf;
		}

		async get(path) {
			const res = await fetch('zabbix.php?action=incidentadvisor.api.get&path=' + encodeURIComponent(path),
				{credentials: 'same-origin'});
			return this.parse(res);
		}

		async post(path, body) {
			const form = new FormData();
			form.append('path', path);
			form.append('body', JSON.stringify(body || {}));
			form.append('_csrf_token', this.csrf);
			const res = await fetch('zabbix.php?action=incidentadvisor.api.post',
				{method: 'POST', body: form, credentials: 'same-origin'});
			return this.parse(res);
		}

		async parse(res) {
			const text = await res.text();
			let data = null;
			try {
				data = text ? JSON.parse(text) : null;
			} catch (e) {
				throw new Error(res.ok ? 'Ответ не JSON' : res.status + ' ' + res.statusText);
			}
			if (!res.ok) throw new Error((data && data.error) || res.status + ' ' + res.statusText);
			return data;
		}
	}

	// ---------- передача смены ----------

	function lastNight(now) {
		const end = new Date(now);
		end.setHours(8, 0, 0, 0);
		if (end > now) end.setDate(end.getDate() - 1);
		const start = new Date(end);
		start.setDate(start.getDate() - 1);
		start.setHours(20);
		return [start, end];
	}

	function shiftPanel(api) {
		const localValue = date => {
			const pad = n => String(n).padStart(2, '0');
			return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
		};
		const field = () => el('input', {type: 'datetime-local', class: 'ia-field', required: true});
		const from = field(), to = field();
		const output = el('div', {class: 'ia-shift-result', role: 'status', 'aria-live': 'polite'});
		const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
		let request = 0, custom = false;
		async function load() {
			const current = ++request;
			const start = new Date(from.value).getTime() / 1000;
			const end = new Date(to.value).getTime() / 1000;
			if (!Number.isFinite(start) || !Number.isFinite(end) || start < 0 || end <= start || end > Date.now() / 1000) {
				output.textContent = 'Проверьте начало и конец прошедшей смены.';
				return;
			}
			output.textContent = 'Загружаю сводку…';
			try {
				const report = await api.get(`/api/shift-summary?from=${start}&to=${end}`);
				if (current !== request) return;
				const line = (label, section) => el('p', {}, el('strong', {}, label + ' — ' + section.total),
					section.examples.length ? '. ' + section.examples.join(' · ') : '');
				output.replaceChildren(
					line('Остались открытыми к концу смены', report.open),
					line('Начались за смену', report.started), line('Закрылись за смену', report.resolved),
					el('p', {}, el('strong', {}, 'Разборы за смену — ' + report.analyses.total)),
					...report.analyses.examples.map(a => el('p', {},
						el('a', {href: '#incident=' + encodeURIComponent(a.incidentId)}, a.title),
						a.summary ? ' — ' + a.summary : '')));
			} catch (error) {
				if (current === request) output.textContent = 'Не удалось загрузить сводку. ' + error.message;
			}
		}
		const form = el('form', {class: 'ia-shift-form', onsubmit: e => { e.preventDefault(); load(); },
			oninput: () => { custom = true; ++request; output.replaceChildren(); }},
			el('label', {}, 'Начало смены', from), el('label', {}, 'Конец смены', to),
			el('button', {type: 'submit', class: 'ia-btn ia-btn-primary ia-btn-sm'}, 'Показать сводку'));
		const panel = el('details', {class: 'ia-details', ontoggle: () => {
			if (!panel.open || custom) return;
			const [start, end] = lastNight(new Date()).map(localValue);
			if (!request || end !== to.value) {
				from.value = start;
				to.value = end;
				load();
			}
		}}, el('summary', {}, 'Сводка за смену'),
			el('div', {class: 'ia-shift-body'}, el('p', {class: 'ia-muted'}, 'Местное время · ' + zone), form, output));
		return panel;
	}

	function table(headers, rows) {
		return el('div', {class: 'ia-table-wrap'}, el('table', {class: 'ia-table'},
			el('thead', {}, el('tr', {}, headers.map(header => el('th', {scope: 'col'}, header)))),
			el('tbody', {}, rows.map(row => el('tr', {}, row.map(cell => el('td', {}, cell)))))));
	}

	const suggestionTitles = {
		WINDOW: 'Увеличить окно наблюдения',
		RECOVERY: 'Добавить условие восстановления',
		THRESHOLD: 'Изменить порог срабатывания'
	};

	class NoisyTriggersPage {
		constructor(root, api) {
			this.api = api;
			this.busy = false;
			this.minutes = el('input', {type: 'number', min: 1, max: 1440, step: 1, required: true,
				class: 'ia-field', value: '5'});
			this.minutes.value = '5';
			this.refresh = el('button', {type: 'submit', class: 'ia-btn ia-btn-ghost'}, 'Обновить рейтинг');
			this.status = el('p', {class: 'ia-muted', role: 'status'});
			this.results = el('div', {});
			root.append(el('a', {href: 'zabbix.php?action=incidentadvisor.view'}, '← Инциденты'),
				el('form', {class: 'ia-noise-controls', onsubmit: e => { e.preventDefault(); this.load(); }},
					el('label', {}, 'Короткое восстановление, минут ', this.minutes), this.refresh),
				this.status, this.results);
		}

		setBusy(busy) {
			this.busy = this.minutes.disabled = this.refresh.disabled = busy;
		}

		async load(message = '') {
			if (this.busy) return;
			this.setBusy(true);
			this.results.replaceChildren();
			this.status.textContent = message + 'Загружаю события за неделю…';
			try {
				const report = await this.api.get('/api/noisy-triggers?shortMinutes=' + encodeURIComponent(this.minutes.value));
				const headers = ['Триггер', 'Срабатываний', 'Средняя длительность закрытых',
					'Самозакрылись за < ' + report.shortMinutes + ' мин', 'Предложения'];
				this.status.textContent = message + 'За 7 дней, ' + fmtTime(report.from) + ' — ' + fmtTime(report.to)
					+ '. В рейтинг входят триггеры с ' + report.minShortRecoveries + ' и более короткими самовосстановлениями.';
				this.results.replaceChildren(report.rows.length ? table(headers, report.rows.map(row => [
					el('span', {}, row.name, el('small', {class: 'ia-muted'}, ' #' + row.triggerId)),
					row.firings, fmtSpan(row.meanSeconds * 1000) + ' (' + row.closed + ' закр.)',
					row.shortRecoveries + ' из ' + row.firings + ' (' + fmtNumber(100 * row.shortShare) + '%)',
					this.proposals(row, report.shortMinutes)
				])) : el('p', {}, 'За этот период шумных триггеров не найдено.'));
			} catch (error) {
				this.status.textContent = message + 'Не удалось загрузить рейтинг. ' + error.message;
			} finally {
				this.setBusy(false);
			}
		}

		proposals(row, minutes) {
			if (!row.suggestions.length) return 'Проверьте окно, порог и условие восстановления вручную в Zabbix.';
			return el('details', {class: 'ia-noise-rules'},
				el('summary', {}, 'Показать варианты (' + row.suggestions.length + ')'),
				el('p', {}, 'Условие проблемы сейчас', el('code', {}, row.suggestions[0].before)),
				row.suggestions.map(s => el('div', {}, suggestionTitles[s.kind], el('code', {}, s.after),
					row.canApply && el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm',
						onclick: () => this.apply(row, minutes, s)}, 'Применить'))));
		}

		async apply(row, minutes, suggestion) {
			if (this.busy || !row.canApply) return;
			if (!window.confirm(row.name + ' #' + row.triggerId + '\n\nУсловие проблемы сейчас\n' + suggestion.before
					+ '\n\n' + suggestionTitles[suggestion.kind] + '\n' + suggestion.after + '\n\nПрименить это изменение в Zabbix?')) return;
			this.setBusy(true);
			this.status.textContent = 'Применяю изменение…';
			try {
				await this.api.post('/api/noisy-triggers/' + row.triggerId + '/apply',
					{confirmed: true, shortMinutes: minutes, suggestion});
			} catch (error) {
				this.results.replaceChildren();
				this.status.textContent = 'Не удалось подтвердить изменение. ' + error.message + ' Обновите рейтинг.';
				return;
			} finally {
				this.setBusy(false);
			}
			await this.load('Триггер #' + row.triggerId + ' обновлён. ');
		}
	}

	// ---------- неизменяемые снимки оценки ----------

	const EVALUATION_PAGE_SIZE = 50;
	const evaluationValue = value => value === null || value === undefined || value === '' ? '—' : String(value);

	function evaluationRatio(numerator, denominator) {
		const n = Number.isFinite(numerator) ? numerator : null;
		const d = Number.isFinite(denominator) ? denominator : null;
		const fraction = `${evaluationValue(n)} / ${evaluationValue(d)}`;
		if (n === null || d === null || d <= 0) return fraction + ' (недоступно)';
		const percent = (n * 100 / d).toFixed(2).replace(/\.?0+$/, '');
		return `${fraction} (${percent}%)`;
	}

	function evaluationDuration(value) {
		if (value === null || value === undefined) return '—';
		// Jackson Java Duration может быть числом секунд или строкой ISO-8601.
		if (typeof value === 'number' && Number.isFinite(value)) return fmtNumber(value) + ' с';
		return typeof value === 'string' ? value : '—';
	}

	function evaluationMetrics(report) {
		const metrics = [
			['Однозначно сопоставлено / все сбои', evaluationRatio(report.matched, report.faults)],
			['Источник на 1-м месте / все сбои', evaluationRatio(report.sourceCorrect, report.faults)],
			['Источник в топ-3 / все сбои', evaluationRatio(report.sourceInTop3, report.faults)],
			['Источник на 1-м месте / сопоставленные', evaluationRatio(report.sourceCorrect, report.matched)],
			['Источник в топ-3 / сопоставленные', evaluationRatio(report.sourceInTop3, report.matched)],
			['Среднее время до ответа', evaluationDuration(report.meanTimeToAnswer) +
				' · наблюдений: ' + evaluationValue(report.timeToAnswerObservations)],
			['Baseline, верно / парные наблюдения', evaluationRatio(report.baselineCorrectCount, report.baselineObservations)],
			['Advisor, верно / те же пары', evaluationRatio(report.pairedAdvisorCorrectCount, report.baselineObservations)],
			['Инциденты вне окон сбоев', Array.isArray(report.outsideWindowIncidentIds)
				? String(report.outsideWindowIncidentIds.length) : '—']
		];
		if (report.baseline && report.advisor) {
			metrics.push(
				['Zabbix, источник верен / все сбои', evaluationRatio(report.baseline.top1, report.baseline.faults)],
				['Zabbix, без триггера', evaluationValue(report.baseline.missed)],
				['Zabbix, неоднозначное сопоставление', evaluationValue(report.baseline.ambiguous)],
				['Zabbix, среднее время до первого триггера', evaluationDuration(report.baseline.meanTime) +
					' · наблюдений: ' + evaluationValue(report.baseline.timed)],
				['Advisor, неопределённые ответы', evaluationValue(report.advisor.uncertain)]
			);
		}
		return metrics;
	}

	function evaluationByType(rows) {
		const groups = new Map();
		rows.forEach(row => {
			const type = row.type == null || row.type === '' ? null : String(row.type);
			if (!groups.has(type)) groups.set(type, {faults: 0, matched: 0, top1: 0, top3: 0, baseline: 0, baselineCorrect: 0, pairedCorrect: 0});
			const group = groups.get(type);
			group.faults++;
			if (row.matchStatus !== 'MATCHED') return;
			group.matched++;
			if (row.rankOfExpected === 1) group.top1++;
			if (Number.isInteger(row.rankOfExpected) && row.rankOfExpected > 0 && row.rankOfExpected <= 3) group.top3++;
			if (typeof row.baselineCorrect === 'boolean') {
				group.baseline++;
				if (row.baselineCorrect) group.baselineCorrect++;
				if (row.rankOfExpected === 1) group.pairedCorrect++;
			}
		});
		return Array.from(groups, ([type, group]) => [evaluationValue(type), String(group.faults),
			evaluationRatio(group.matched, group.faults), evaluationRatio(group.top1, group.faults),
			evaluationRatio(group.top3, group.faults), evaluationRatio(group.baselineCorrect, group.baseline),
			evaluationRatio(group.pairedCorrect, group.baseline)]);
	}

	function evaluationComposition(run) {
		if (!Array.isArray(run.labels) || !Array.isArray(run.incidents)) return null;
		// Сравниваем все сохранённые входы, а не только количества или id.
		const sorted = values => values.map(value => JSON.stringify(value)).sort();
		return JSON.stringify([sorted(run.labels), sorted(run.incidents)]);
	}

	class EvaluationPanel {
		constructor(api) {
			this.api = api;
			this.offset = 0;
			this.summaries = [];
			this.loaded = false;
			this.listLoading = false;
			this.listRequest = 0;
			this.reportRequest = 0;
			this.selected = {A: '', B: ''};
			this.runs = {A: null, B: null};
			this.status = el('div', {class: 'ia-eval-status', role: 'status', 'aria-live': 'polite'});
			this.results = el('div', {class: 'ia-eval-results'});
			this.page = el('span', {class: 'ia-muted'});
			this.prev = el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm',
				onclick: () => this.loadPage(Math.max(0, this.offset - EVALUATION_PAGE_SIZE))}, 'Назад');
			this.next = el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm',
				onclick: () => this.loadPage(this.offset + EVALUATION_PAGE_SIZE)}, 'Далее');
			this.refresh = el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm',
				onclick: () => this.loadPage(this.offset)}, 'Обновить список');
			this.selects = {};
			['A', 'B'].forEach(side => {
				this.selects[side] = el('select', {class: 'ia-field', 'aria-label': 'Снимок ' + side,
					onchange: () => this.select(side, this.selects[side].value)});
			});
			this.panel = el('details', {class: 'ia-details ia-evaluation', ontoggle: () => {
				if (this.panel.open && !this.loaded && !this.listLoading) this.loadPage(this.offset);
			}}, el('summary', {}, 'Точность'),
				el('div', {class: 'ia-eval-body'},
					this.weeklyFeedbackPanel(),
					el('p', {class: 'ia-muted'}, 'Неизменяемые снимки входов оценщика и отчёта за окно, а не полные запуски сценариев. '
						+ 'Создание снимков выполняется отдельно на сервере.'),
					el('div', {class: 'ia-eval-controls'}, this.refresh, this.prev, this.next, this.page),
					this.status,
					el('div', {class: 'ia-eval-selects'}, ['A', 'B'].map(side =>
						el('label', {}, 'Снимок ' + side, this.selects[side]))), this.results));
			this.renderControls();
		}

		weeklyFeedbackPanel() {
			const content = el('div', {'aria-live': 'polite'});
			const load = async () => {
				if (refresh.disabled) return;
				refresh.disabled = true;
				try {
					const weeks = await this.api.get('/api/evaluation/feedback/weekly');
					content.replaceChildren(weeks.length
						? table(['Неделя с (UTC)', 'Верные / оценённые разборы'], weeks.map(w =>
							[w.week, evaluationRatio(w.correct, w.total)]))
						: el('p', {class: 'ia-muted'}, 'Оценок инженеров пока нет.'));
				} catch (e) {
					content.textContent = 'Не удалось загрузить оценки инженеров.';
				} finally {
					refresh.disabled = false;
				}
			};
			const refresh = el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm', onclick: load}, 'Обновить оценки');
			const panel = el('details', {class: 'ia-details', ontoggle: () => { if (panel.open) load(); }},
				el('summary', {}, 'Оценки инженеров по неделям'),
				el('p', {class: 'ia-muted'}, 'Для каждой версии разбора берётся последняя оценка. Неделя считается по дате этой оценки.'),
				content, refresh);
			return panel;
		}

		renderControls() {
			this.prev.disabled = this.offset === 0;
			this.next.disabled = this.summaries.length < EVALUATION_PAGE_SIZE;
			this.page.textContent = `Страница ${Math.floor(this.offset / EVALUATION_PAGE_SIZE) + 1}`;
			['A', 'B'].forEach(side => {
				const selected = this.selected[side];
				const options = this.summaries.slice();
				if (selected && !options.some(item => item.id === selected)) {
					const run = this.runs[side];
					options.unshift(run || {id: selected});
				}
				this.selects[side].replaceChildren(el('option', {value: ''}, 'Не выбран'),
					...options.map(item => el('option', {value: item.id},
						`${evaluationValue(item.createdAt)} · ${evaluationValue(item.id)}`)));
				this.selects[side].value = selected;
			});
		}

		async loadPage(offset) {
			const request = ++this.listRequest;
			this.listLoading = true;
			this.status.textContent = 'Загружаю список снимков…';
			try {
				const data = await this.api.get(`/api/evaluation/runs?limit=${EVALUATION_PAGE_SIZE}&offset=${offset}`);
				if (request !== this.listRequest) return;
				if (!Array.isArray(data) || data.some(item => !item || typeof item.id !== 'string')) throw new Error();
				this.summaries = data;
				this.offset = offset;
				this.loaded = true;
				this.status.textContent = data.length ? '' : 'На этой странице снимков нет.';
				this.renderControls();
			} catch (error) {
				if (request === this.listRequest) this.status.textContent = 'Не удалось загрузить список снимков. Попробуйте обновить.';
			} finally {
				if (request === this.listRequest) this.listLoading = false;
			}
		}

		async select(side, id) {
			this.selected[side] = id;
			this.runs[side] = null;
			const request = ++this.reportRequest;
			// При смене любого селектора загружаем обе стороны заново: старые ответы не перезапишут выбор.
			this.renderControls();
			this.results.replaceChildren(el('p', {class: 'ia-muted'}, id || this.selected.A || this.selected.B
				? 'Загружаю выбранные снимки…' : 'Выберите снимок A или B.'));
			const sides = ['A', 'B'].filter(key => this.selected[key]);
			if (!sides.length) return;
			const ids = sides.map(key => this.selected[key]);
			const responses = await Promise.all(sides.map(async (key, index) => {
				try {
					const run = await this.api.get('/api/evaluation/runs/' + encodeURIComponent(ids[index]));
					if (!run || run.id !== ids[index] || !run.report || typeof run.report !== 'object') throw new Error();
					return run;
				} catch (error) { return null; }
			}));
			if (request !== this.reportRequest) return;
			sides.forEach((key, index) => { this.runs[key] = responses[index]; });
			this.renderControls();
			this.renderResults();
		}

		renderResults() {
			const parts = [];
			const a = this.runs.A, b = this.runs.B;
			if (a && b) {
				const fields = ['schemaVersion', 'methodologyVersion', 'scope', 'from', 'to'];
				const different = fields.some(key => a[key] !== b[key]);
				const ca = evaluationComposition(a), cb = evaluationComposition(b);
				const metadataKnown = fields.every(key => a[key] !== null && a[key] !== undefined && b[key] !== null && b[key] !== undefined);
				parts.push(el('div', {class: 'ia-eval-warning'},
					!metadataKnown ? 'Версии, область или окна указаны не полностью. '
						: different ? 'Версии, область или окна снимков различаются. ' : 'Версии, область и окна совпадают. ',
					ca === null || cb === null ? 'Состав входов невозможно сравнить. '
						: ca !== cb ? 'Состав сохранённых входов различается. ' : 'Сохранённые входы совпадают. ',
					'Сравнение показателей не доказывает изменение качества: проверьте сопоставимость данных.'));
				const am = evaluationMetrics(a.report), bm = evaluationMetrics(b.report);
				parts.push(el('h3', {class: 'ia-h'}, 'Сравнение A / B'),
					table(['Показатель', 'A', 'B'], am.map((row, index) => [row[0], row[1], bm[index][1]])));
			}
			['A', 'B'].forEach(side => {
				if (!this.selected[side]) return;
				const run = this.runs[side];
				if (!run) {
					parts.push(el('div', {class: 'ia-eval-warning'}, `Снимок ${side} не загрузился. `,
						el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm',
							onclick: () => this.select(side, this.selected[side])}, 'Повторить')));
					return;
				}
				parts.push(this.runDetails(side, run));
			});
			this.results.replaceChildren(...parts);
		}

		runDetails(side, run) {
			const report = run.report;
			const statuses = {MATCHED: 'Сопоставлен', AMBIGUOUS: 'Неоднозначно', NO_INCIDENT: 'Нет инцидента', NO_ANALYSIS: 'Нет разбора'};
			const rows = Array.isArray(report.rows) ? report.rows : [];
			return el('section', {class: 'ia-eval-run'},
				el('h3', {class: 'ia-h'}, 'Снимок ' + side),
				el('p', {class: 'ia-eval-meta'}, 'ID: ', evaluationValue(run.id), ' · создан: ', evaluationValue(run.createdAt),
					' · окно [from, to): ', evaluationValue(run.from), ' — ', evaluationValue(run.to),
					' · схема: ', evaluationValue(run.schemaVersion), ' · методика: ', evaluationValue(run.methodologyVersion),
					' · область: ', evaluationValue(run.scope),
					Array.isArray(run.algorithmVersions) && run.algorithmVersions.length
						? ' · алгоритм: ' + run.algorithmVersions.join(', ')
						: (run.algorithmVersion ? ' · алгоритм: ' + evaluationValue(run.algorithmVersion) : '')),
				table(['Показатель', 'Значение'], evaluationMetrics(report)),
				Array.isArray(report.outsideWindowIncidentIds) && report.outsideWindowIncidentIds.length
					? el('details', {class: 'ia-eval-outside'}, el('summary', {}, 'ID инцидентов вне окон сбоев'),
						el('ul', {}, report.outsideWindowIncidentIds.map(id => el('li', {}, evaluationValue(id))))) : null,
				el('p', {class: 'ia-muted'}, 'Сопоставление по времени не доказывает причинную связь. '
					+ 'Top-1 и top-3 считаются по выбранным разборам. '
					+ 'Baseline — хост первой проблемы выбранного инцидента; сравнение только на тех же парах с известным эталоном и baseline.'),
				el('p', {class: 'ia-muted'}, 'Инциденты вне окон размеченных сбоев не являются доказанными ложными тревогами; '
					+ 'интерпретация зависит от полноты разметки.'),
				el('h4', {class: 'ia-h'}, 'По типам сбоев'),
				rows.length ? table(['Тип', 'Всего сбоев', 'Сопоставлено / все', 'Top-1 / все', 'Top-3 / все',
					'Baseline / пары', 'Advisor / те же пары'], evaluationByType(rows))
					: el('p', {class: 'ia-muted'}, Array.isArray(report.rows) ? 'Сбоев в снимке нет.' : 'Данные по типам недоступны.'),
				el('h4', {class: 'ia-h'}, 'По сбоям'),
				rows.length ? table(['Сценарий', 'Сбой', 'Тип', 'Статус', 'Эталон', 'Прогноз', 'Ранг эталона',
					'Инцидент', 'Кандидаты', 'Время до ответа', 'Baseline', 'Baseline верен'], rows.map(row => [
					evaluationValue(row.scenarioId), evaluationValue(row.faultId), evaluationValue(row.type),
					row.outcome === 'UNCERTAIN' ? 'Неопределённый ответ'
						: (statuses[row.matchStatus] || evaluationValue(row.matchStatus)), evaluationValue(row.expectedSource),
					evaluationValue(row.predictedSource), evaluationValue(row.rankOfExpected), evaluationValue(row.incidentId),
					Array.isArray(row.candidates) ? String(row.candidates.length) : '—', evaluationDuration(row.timeToAnswer),
					evaluationValue(row.baselineSource), row.baselineCorrect === true ? 'Да' : row.baselineCorrect === false ? 'Нет' : '—'
				])) : el('p', {class: 'ia-muted'}, Array.isArray(report.rows) ? 'Сбоев в снимке нет.' : 'Данные по сбоям недоступны.'));
		}
	}

	// ---------- приложение ----------

	class App {
		constructor(root) {
			this.root = root;
			this.api = new Api(root.dataset.csrf);
			this.canWrite = root.dataset.canWrite === '1';
			this.incidents = [];
			this.filter = 'all';
			this.query = '';
			this.selected = new URLSearchParams(location.hash.slice(1)).get('incident');
			this.paused = false;
			this.listKey = null;
			this.cardKey = null;
			this.detail = null;
			this.updatedAt = null;

			this.info = el('div', {class: 'ia-info'}, el('span', {class: 'ia-muted'}, 'Подключаюсь к сервису…'));
			this.liveText = el('span', {class: 'ia-live-text'}, 'загрузка');
			this.liveBtn = el('button', {type: 'button', class: 'ia-live', title: 'Автообновление каждые 10 с',
				onclick: () => this.togglePause()}, el('span', {class: 'ia-live-dot'}), this.liveText);
			this.refreshBtn = el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm', title: 'Обновить сейчас',
				onclick: () => this.refresh(true)}, '↻ Обновить');
			this.banner = el('div', {class: 'ia-banner', hidden: true});
			this.stats = el('div', {class: 'ia-stats'});

			this.search = el('input', {type: 'search', class: 'ia-field ia-search', placeholder: 'Поиск: триггер, хост, источник',
				'aria-label': 'Поиск инцидентов', oninput: () => { this.query = this.search.value.trim().toLowerCase(); this.renderList(true); }});
			this.filters = el('div', {class: 'ia-segmented', role: 'tablist'}, FILTERS.map(([key, label]) =>
				el('button', {type: 'button', role: 'tab', 'data-filter': key, class: key === this.filter ? 'ia-on' : null,
					onclick: () => this.setFilter(key)}, label)));
			this.list = el('div', {class: 'ia-list', tabindex: '0', role: 'listbox', 'aria-label': 'Инциденты',
				onkeydown: e => this.onListKey(e)});
			this.cardBody = el('div', {class: 'ia-card-body'});
			this.feedback = el('div', {class: 'ia-feedback-slot'});
			this.feedbackFor = null;
			this.card = el('section', {class: 'ia-card'}, this.cardBody, this.feedback);
			this.toastBox = el('div', {class: 'ia-toasts', 'aria-live': 'polite'});

			root.append(
				el('header', {class: 'ia-header'}, this.info,
					el('div', {class: 'ia-header-actions'},
						el('a', {href: 'zabbix.php?action=incidentadvisor.noise'}, 'Шумные триггеры'), this.liveBtn, this.refreshBtn)),
				this.banner,
				shiftPanel(this.api),
				root.dataset.canManageRetention === '1' ? this.retentionPanel() : document.createDocumentFragment(),
				root.dataset.canManageRetention === '1' ? new EvaluationPanel(this.api).panel : document.createDocumentFragment(),
				this.stats,
				el('div', {class: 'ia-layout'},
					el('aside', {class: 'ia-side'},
						el('div', {class: 'ia-toolbar'}, this.search, this.filters),
						this.list),
					this.card),
				this.toastBox);
			this.renderEmptyCard();
		}

		async start() {
			this.loadInfo();
			this.list.replaceChildren(...[0, 1, 2, 3].map(() => el('div', {class: 'ia-item ia-skeleton'})));
			await this.refresh(true);
			setInterval(() => {
				this.tickClock();
				if (!this.paused && !document.hidden) this.refresh(false);
			}, POLL_MS);
			document.addEventListener('visibilitychange', () => {
				if (!document.hidden && !this.paused) this.refresh(false);
			});
			window.addEventListener('hashchange', () => {
				const id = new URLSearchParams(location.hash.slice(1)).get('incident');
				if (id && id !== this.selected) this.select(id);
			});
		}

		// ---------- шапка ----------

		retentionPanel() {
			const path = '/api/settings/retention';
			const incidents = el('input', {type: 'text', class: 'ia-field', required: true, disabled: true});
			const llmAudit = el('input', {type: 'text', class: 'ia-field', required: true, disabled: true});
			const save = el('button', {type: 'submit', class: 'ia-btn ia-btn-primary ia-btn-sm', disabled: true},
				'Сохранить');
			const status = el('span', {role: 'status'});
			let loading = false;
			const showSettings = settings => {
				incidents.value = settings.incidents;
				llmAudit.value = settings.llmAudit;
			};
			const setDisabled = disabled => {
				incidents.disabled = llmAudit.disabled = save.disabled = disabled;
			};
			const form = el('form', {class: 'ia-retention-form', onsubmit: async e => {
				e.preventDefault();
				setDisabled(true);
				status.textContent = 'Сохраняю…';
				try {
					showSettings(await this.api.post(path, {incidents: incidents.value, llmAudit: llmAudit.value}));
					status.textContent = 'Сохранено. Сроки применятся при ближайшей очистке.';
				} catch (error) {
					status.textContent = 'Не удалось сохранить: ' + error.message;
				} finally {
					setDisabled(false);
				}
			}},
				el('label', {}, 'Закрытые инциденты — с момента закрытия', incidents),
				el('label', {}, 'Журнал LLM — с момента записи', llmAudit),
				el('div', {class: 'ia-retention-actions'}, save, status));
			const panel = el('details', {class: 'ia-retention', ontoggle: async () => {
				if (!panel.open || incidents.value || loading) return;
				loading = true;
				status.textContent = 'Загружаю настройки…';
				try {
					showSettings(await this.api.get(path));
					setDisabled(false);
					status.textContent = '';
				} catch (error) {
					status.textContent = 'Не удалось загрузить настройки: ' + error.message;
				} finally {
					loading = false;
				}
			}},
				el('summary', {}, 'Хранение данных'),
				el('p', {class: 'ia-muted'}, 'Примеры сроков: 30d — 30 дней, 12h — 12 часов. Просроченные записи удаляются при ежедневной очистке.'),
				form);
			return panel;
		}

		async loadInfo() {
			try {
				const info = await this.api.get('/api/info');
				this.info.replaceChildren(
					el('span', {class: 'ia-info-item'}, el('span', {class: 'ia-dot ia-dot-' + (info.zabbixVersion ? 'ok' : 'bad')}),
						info.zabbixVersion ? `Zabbix API ${info.zabbixVersion}` : `Zabbix недоступен: ${info.zabbixError || ''}`),
					el('span', {class: 'ia-info-item'}, el('span', {class: 'ia-dot ia-dot-' + (info.llmEnabled ? 'ok' : 'muted')}),
						info.llmEnabled ? `LLM: ${info.llmModel}` : 'LLM выключена — объяснение по шаблону'),
					el('span', {class: 'ia-info-item ia-muted'}, `разбор через ${info.analysisDelaySeconds} с после начала`));
			} catch (e) {
				this.info.replaceChildren(el('span', {class: 'ia-info-item'}, el('span', {class: 'ia-dot ia-dot-bad'}),
					'Сервис недоступен: ' + e.message));
			}
		}

		togglePause() {
			this.paused = !this.paused;
			this.liveBtn.classList.toggle('ia-paused', this.paused);
			this.tickClock();
			if (!this.paused) this.refresh(false);
		}

		tickClock() {
			this.root.querySelectorAll('.ia-ago[data-ts]').forEach(n => { n.textContent = fmtAgo(n.dataset.ts); });
			this.root.querySelectorAll('.ia-dur[data-from]').forEach(n => { n.textContent = fmtSpan(Date.now() - ms(n.dataset.from)); });
			this.liveText.textContent = this.paused ? 'пауза'
				: this.updatedAt ? 'обновлено ' + fmtAgo(new Date(this.updatedAt).toISOString()) : 'загрузка';
		}

		showBanner(text) {
			this.banner.hidden = !text;
			this.banner.textContent = text || '';
		}

		toast(text, tone) {
			const t = el('div', {class: `ia-toast ia-toast-${tone || 'ok'}`}, text);
			this.toastBox.append(t);
			setTimeout(() => t.classList.add('ia-toast-out'), 2600);
			setTimeout(() => t.remove(), 3000);
		}

		// ---------- данные ----------

		async refresh(force) {
			if (this.loading) return;
			this.loading = true;
			this.refreshBtn.disabled = true;
			try {
				const incidents = await this.api.get('/api/incidents?limit=200');
				this.showBanner(null);
				const key = JSON.stringify(incidents);
				if (force || key !== this.listKey) {
					this.listKey = key;
					this.incidents = incidents;
					this.renderStats();
					this.renderList(false);
				}
				this.updatedAt = Date.now();
				if (!this.selected && incidents.length) this.select(incidents[0].id, true);
				else if (this.selected) await this.loadCard(!force);
			} catch (e) {
				this.showBanner(`Нет связи с сервисом: ${e.message}. Данные на экране — последние полученные, повтор через 10 с.`);
				if (!this.incidents.length) this.list.replaceChildren(this.emptyState('⚠', 'Не удалось загрузить инциденты', e.message));
			} finally {
				this.loading = false;
				this.refreshBtn.disabled = false;
				this.tickClock();
			}
		}

		renderStats() {
			const all = this.incidents;
			const open = all.filter(i => i.status === 'OPEN').length;
			const done = all.filter(i => i.analysisStatus === 'DONE').length;
			const failed = all.filter(i => i.analysisStatus === 'FAILED').length;
			const problems = all.reduce((n, i) => n + (i.problemCount || 1), 0);
			const stat = (value, label, tone) => el('div', {class: 'ia-stat' + (tone ? ' ia-stat-' + tone : '')},
				el('div', {class: 'ia-stat-value'}, value), el('div', {class: 'ia-stat-label'}, label));
			this.stats.replaceChildren(
				stat(open, 'открыто', open ? 'bad' : null),
				stat(all.length, 'инцидентов'),
				stat(problems, 'проблем Zabbix в них'),
				stat(done, 'разобрано', 'ok'));
			if (failed) this.stats.append(stat(failed, 'с ошибкой разбора', 'bad'));
		}

		setFilter(key) {
			this.filter = key;
			this.filters.querySelectorAll('button').forEach(b => b.classList.toggle('ia-on', b.dataset.filter === key));
			this.renderList(true);
		}

		visible() {
			const q = this.query;
			return this.incidents.filter(i => this.filter === 'all' || i.status === this.filter).filter(i => !q
				|| [i.triggerName, i.topSuspect, ...(i.hosts || []).map(h => h.host)].some(s => s && s.toLowerCase().includes(q)));
		}

		renderList(resetScroll) {
			const scroll = this.list.scrollTop;
			const items = this.visible();
			if (!items.length) {
				this.list.replaceChildren(this.incidents.length
					? this.emptyState('⌕', 'Ничего не найдено', 'Измените фильтр или строку поиска.')
					: this.emptyState('✓', 'Инцидентов пока нет', 'Как только в Zabbix откроется проблема, здесь появится её разбор.'));
				return;
			}
			this.list.replaceChildren(...items.map(i => this.listItem(i)));
			this.list.scrollTop = resetScroll ? 0 : scroll;
		}

		listItem(i) {
			const [statusText, statusTone] = STATUS[i.status] || [i.status, 'muted'];
			const [analysisText, analysisTone] = ANALYSIS[i.analysisStatus] || [i.analysisStatus, 'muted'];
			return el('button', {type: 'button', role: 'option', class: 'ia-item ia-item-sev-' + i.severity
					+ (i.id === this.selected ? ' ia-selected' : '') + (i.status === 'RESOLVED' ? ' ia-item-resolved' : ''),
					'data-id': i.id, 'aria-selected': i.id === this.selected ? 'true' : 'false',
					onclick: () => this.select(i.id)},
				el('div', {class: 'ia-item-top'},
					sevPill(i.severity),
					el('span', {class: 'ia-item-time'}, ago(i.startedAt))),
				el('div', {class: 'ia-item-title'}, i.triggerName || 'Без названия'),
				el('div', {class: 'ia-item-meta'},
					pill(statusText, statusTone),
					pill(analysisText, analysisTone),
					(i.problemCount || 1) > 1 ? pill(`${i.problemCount} проблем`, 'accent', 'Связанные проблемы объединены в один инцидент') : null,
					i.topSuspect ? el('span', {class: 'ia-item-suspect', title: 'Вероятный источник'}, '→ ', el('b', {}, i.topSuspect)) : null));
		}

		onListKey(e) {
			if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return;
			const items = this.visible();
			if (!items.length) return;
			e.preventDefault();
			const at = items.findIndex(i => i.id === this.selected);
			const next = items[Math.max(0, Math.min(items.length - 1, at + (e.key === 'ArrowDown' ? 1 : -1)))];
			this.select(next.id);
			const node = this.list.querySelector(`[data-id="${next.id}"]`);
			if (node) node.scrollIntoView({block: 'nearest'});
		}

		select(id, quiet) {
			if (this.selected !== id) {
				this.selected = id;
				this.cardKey = null;
				history.replaceState(null, '', '#incident=' + encodeURIComponent(id));
			}
			this.list.querySelectorAll('.ia-item').forEach(n => {
				const on = n.dataset.id === id;
				n.classList.toggle('ia-selected', on);
				n.setAttribute('aria-selected', on ? 'true' : 'false');
			});
			if (!quiet || !this.detail) this.cardBody.replaceChildren(this.skeletonCard());
			return this.loadCard(false);
		}

		async loadCard(quiet) {
			const id = this.selected;
			let d;
			try {
				d = await this.api.get('/api/incidents/' + id);
			} catch (e) {
				if (!quiet && id === this.selected) {
					this.cardBody.replaceChildren(this.emptyState('⚠', 'Инцидент не загрузился', e.message));
				}
				return;
			}
			if (id !== this.selected) return;
			const key = JSON.stringify(d);
			if (key === this.cardKey) return;
			this.cardKey = key;
			this.detail = d;
			this.renderCard(d);
		}

		// ---------- карточка ----------

		renderEmptyCard() {
			this.cardBody.replaceChildren(this.emptyState('◎', 'Выберите инцидент', 'Слева — инциденты: связанные проблемы Zabbix, собранные в один разбор.'));
		}

		/** Перерисовать, сохранив раскрытые блоки. Форма оценки живёт отдельно и не трогается. */
		renderCard(d) {
			const open = new Set([...this.cardBody.querySelectorAll('details[data-key]')]
				.filter(n => n.open).map(n => n.dataset.key));
			const closed = new Set([...this.cardBody.querySelectorAll('details[data-key]')]
				.filter(n => !n.open).map(n => n.dataset.key));
			const sameIncident = this.cardBody.dataset.id === d.id;
			this.cardBody.dataset.id = d.id;
			this.cardBody.replaceChildren(...this.cardParts(d));
			if (sameIncident) {
				this.cardBody.querySelectorAll('details[data-key]').forEach(n => {
					if (open.has(n.dataset.key)) n.open = true;
					if (closed.has(n.dataset.key)) n.open = false;
				});
			}
			const reviewed = d.analysisStatus === 'DONE' ? d.analysis : null;
			const feedbackKey = JSON.stringify([d.id, reviewed?.analyzedAt, d.revision]);
			if (this.feedbackFor !== feedbackKey) {
				this.feedbackFor = feedbackKey;
				this.feedback.replaceChildren(this.canWrite && reviewed ? this.feedbackForm(d.id, reviewed) : '');
			}
		}

		cardParts(d) {
			const a = d.analysis;
			const [statusText, statusTone] = STATUS[d.status] || [d.status, 'muted'];
			const [analysisText, analysisTone] = ANALYSIS[d.analysisStatus] || [d.analysisStatus, 'muted'];
			const problems = d.problems && d.problems.length ? d.problems : [];

			const head = el('div', {class: 'ia-card-head ia-card-sev-' + d.severity},
				el('div', {class: 'ia-card-badges'}, sevPill(d.severity), pill(statusText, statusTone), pill(analysisText, analysisTone),
					problems.length > 1 ? pill(`${problems.length} проблем в инциденте`, 'accent') : null,
					this.canWrite ? el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm ia-card-tools',
						onclick: e => this.reanalyze(d.id, e.currentTarget)}, '↻ Разобрать заново') : null,
					d.status === 'RESOLVED' ? el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm',
						onclick: e => this.downloadPostmortem(d.id, e.currentTarget)}, 'Скачать пост-мортем') : null),
				el('h2', {class: 'ia-card-title'}, d.triggerName),
				el('div', {class: 'ia-card-meta'},
					el('span', {class: 'ia-meta-item'}, el('span', {class: 'ia-meta-label'}, 'Хосты'),
						el('span', {class: 'ia-chips'}, d.hosts.map(hostChip))),
					el('span', {class: 'ia-meta-item'}, el('span', {class: 'ia-meta-label'}, 'Начало'),
						fmtTime(d.startedAt), ' · ', ago(d.startedAt)),
					el('span', {class: 'ia-meta-item'}, el('span', {class: 'ia-meta-label'}, d.resolvedAt ? 'Длился' : 'Идёт'),
						duration(d.startedAt, d.resolvedAt)),
					el('span', {class: 'ia-meta-item'}, el('span', {class: 'ia-meta-label'}, 'Событие'), '#' + d.problemEventId)));

			const parts = [head];
			if (!a) {
				parts.push(this.analysisState(d));
			} else {
				parts.push(
					el('div', {class: 'ia-verdict'},
						el('div', {class: 'ia-verdict-label'}, 'Вывод'),
						el('div', {class: 'ia-verdict-text'}, a.explanation ? a.explanation.summary : 'Объяснения нет.'),
						el('div', {class: 'ia-verdict-meta'},
							a.explanation && a.explanation.generatedBy ? 'написал: ' + a.explanation.generatedBy + ' · ' : '',
							'разобран ', ago(a.analyzedAt),
							a.scope && a.scope.length ? ` · в разборе: ${a.scope.join(', ')}` : '')),
					d.analysisStatus === 'FAILED' && d.analysisError
						? el('div', {class: 'ia-alert ia-alert-bad'}, 'Повторный разбор не удался: ' + d.analysisError) : null,
					d.analysisStatus === 'DONE' ? this.similarSection(d) : null,
					this.suspects(d, a));
				if (d.impact) parts.push(this.impactSection(d.impact));
				parts.push(this.timeline(d, a));
			}
			parts.push(this.problemsSection(d));
			if (d.analysisStatus === 'DONE' && problems.length) parts.push(this.thresholdPanel(d));
			if (a) {
				parts.push(
					this.tableSection('deviations', 'Отклонения метрик', a.deviations.length,
						['Сервис', 'Метрика', 'Обычно', 'Стало', 'Начало отклонения'],
						a.deviations.map(m => [el('b', {}, m.host), m.metric, metricValue(m.expected, m.units),
							metricValue(m.actual, m.units, true), deviationStart(d.startedAt, m.startedAt)]), true),
					this.tableSection('logs', 'Строки логов', a.logEvidence.length, ['Сервис', 'Строка', 'Раз', 'Основание'],
						a.logEvidence.map(l => [el('b', {}, l.host), el('code', {class: 'ia-code'}, l.example), l.count,
							l.assessment ? l.assessment.reason + '. ' + l.assessment.limitation : (l.newInWindow ? pill('новая', 'warn') : '')]), a.logEvidence.length > 0),
					a.explanation && a.explanation.details
						? el('details', {class: 'ia-details', 'data-key': 'explain'},
							el('summary', {}, 'Подробное объяснение'),
							el('pre', {class: 'ia-pre'}, a.explanation.details))
						: null);
			}
			if (d.feedback && d.feedback.length) {
				parts.push(el('details', {class: 'ia-details', 'data-key': 'feedback-history'},
					el('summary', {}, `Оценки инженеров (${d.feedback.length})`),
					el('ul', {class: 'ia-feedback-list'}, d.feedback.map(f => el('li', {},
						pill(f.verdict === 'CORRECT' ? 'верно' : 'неверно', f.verdict === 'CORRECT' ? 'ok' : 'bad'),
						' ', el('b', {}, f.author || 'аноним'), ' · ', ago(f.createdAt),
						f.actualSource ? el('div', {}, 'настоящий источник: ', el('b', {}, f.actualSource)) : null,
						f.comment ? el('div', {class: 'ia-muted'}, f.comment) : null)))));
			}
			// replaceChildren превращает null от отсутствующих разделов в текст «null».
			return parts.filter(Boolean);
		}

		similarSection(d) {
			const key = JSON.stringify([d.id, d.revision, d.analysis.analyzedAt]);
			if (this.similarKey === key) return this.similarPanel;
			const content = el('div', {'aria-live': 'polite'});
			let loaded = false;
			const load = async () => {
				if (refresh.disabled) return;
				refresh.disabled = true;
				content.textContent = 'Ищу предыдущие разборы…';
				try {
					const matches = await this.api.get('/api/incidents/' + d.id + '/similar');
					content.replaceChildren(...(matches.length ? matches.map(m => this.previousIncident(m))
						: [el('p', {class: 'ia-muted'}, 'Похожих завершённых инцидентов в истории нет.')]));
					loaded = true;
				} catch (error) {
					content.textContent = 'Не удалось загрузить похожие инциденты.';
				} finally {
					refresh.disabled = false;
				}
			};
			const refresh = el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm', onclick: load}, 'Обновить');
			const panel = el('details', {class: 'ia-details', 'data-key': 'similar',
				ontoggle: () => { if (panel.open && !loaded) load(); }},
				el('summary', {}, 'Похожие инциденты'), content, refresh);
			this.similarKey = key;
			this.similarPanel = panel;
			return panel;
		}

		previousIncident(m) {
			const date = iso => new Date(iso).toLocaleString();
			const reasons = [];
			if (m.sameSource) reasons.push('тот же предполагаемый источник');
			if (m.commonMetrics) reasons.push('общих отклонившихся метрик: ' + m.commonMetrics);
			if (m.commonLogPatterns) reasons.push('общих шаблонов логов: ' + m.commonLogPatterns);
			return el('article', {class: 'ia-section'},
				el('a', {href: '#incident=' + encodeURIComponent(m.id)}, date(m.startedAt) + ' · ' + m.triggerName),
				el('div', {class: 'ia-muted'}, reasons.join(' · ')),
				m.summary ? el('p', {}, m.summary) : null,
				el('div', {}, 'Восстановлен ' + date(m.resolvedAt)),
				(m.feedback || []).map(f => el('p', {}, el('b', {}, 'Оценка инженера: '),
					f.verdict === 'CORRECT' ? 'верно' : 'неверно',
					f.actualSource ? ' · источник: ' + f.actualSource : '', f.comment ? ' · ' + f.comment : '')),
				(m.comments || []).map(c => el('p', {}, el('b', {}, 'Комментарий Zabbix: '), c.message)),
				m.commentsAvailable === false ? el('p', {class: 'ia-muted'}, 'Часть комментариев Zabbix недоступна.') : null,
				!(m.comments || []).length && !(m.feedback || []).some(f => f.comment)
					? el('p', {class: 'ia-muted'}, 'В доступных записях нет описания решения.') : null);
		}

		async downloadPostmortem(id, button) {
			button.disabled = true;
			try {
				const draft = await this.api.get(`/api/incidents/${id}/postmortem`);
				if (typeof draft?.markdown !== 'string' || !draft.markdown.trim()) throw new Error('Пустой черновик');
				const url = URL.createObjectURL(new Blob([draft.markdown], {type: 'text/markdown;charset=utf-8'}));
				const link = el('a', {href: url, download: `postmortem-${id}.md`});
				document.body.append(link);
				try {
					link.click();
				} finally {
					link.remove();
					setTimeout(() => URL.revokeObjectURL(url), 1000);
				}
			} catch (err) {
				this.toast('Не удалось скачать пост-мортем. ' + err.message, 'bad');
			} finally {
				button.disabled = false;
			}
		}

		analysisState(d) {
			if (d.analysisStatus === 'FAILED') {
				return el('div', {class: 'ia-alert ia-alert-bad'}, el('b', {}, 'Разбор не удался. '), d.analysisError || '',
					el('div', {class: 'ia-muted'}, 'Нажмите «Разобрать заново», когда причина устранена.'));
			}
			const text = d.analysisStatus === 'RUNNING' ? 'Идёт разбор: собираю метрики и логи соседей…'
				: 'Разбор в очереди: ждём, пока наберутся данные после начала проблемы.';
			return el('div', {class: 'ia-alert ia-alert-info'}, el('span', {class: 'ia-spinner'}), text);
		}

		suspects(d, a) {
			if (!a.suspects.length) return null;
			const max = Math.max(...a.suspects.map(s => s.score), 1e-9);
			const hasLeader = !a.diagnosis || a.diagnosis.kind === 'SERVICE' || a.diagnosis.kind === 'PATH';
			return el('div', {class: 'ia-section'},
				el('h3', {class: 'ia-h'}, 'Подозреваемые', el('span', {class: 'ia-h-note'}, 'по убыванию оценки')),
				el('ol', {class: 'ia-suspects'}, a.suspects.map((s, n) => el('li',
					{class: 'ia-suspect' + (n === 0 && hasLeader ? ' ia-suspect-top' : '')},
					el('span', {class: 'ia-rank'}, n + 1),
					el('div', {class: 'ia-suspect-main'},
						el('div', {class: 'ia-suspect-row'},
							el('span', {class: 'ia-suspect-host'}, s.hypothesis?.location === 'PATH'
								? s.host + ' → ' + s.hypothesis.target : s.host),
							s.firstDeviationAt ? el('span', {class: 'ia-muted'}, 'отклонился ', this.offsetCell(d, s.firstDeviationAt)) : null,
							el('span', {class: 'ia-suspect-score'}, fmtNumber(s.score))),
						el('div', {class: 'ia-bar'}, el('span', {style: `width:${Math.max(4, s.score / max * 100)}%`})),
						s.reasons && s.reasons.length ? el('div', {class: 'ia-suspect-reasons'}, [...s.reasons, ...(s.hypothesis?.alternatives || [])].join(' · ')) : null)))));
		}

		offsetCell(d, iso) {
			if (!iso) return '—';
			return el('span', {class: 'ia-offset', title: fmtTime(iso)}, fmtOffset(ms(iso) - ms(d.startedAt)));
		}

		/** Линия времени по сервисам: ● — первое отклонение метрики, ▲ — начало проблемы Zabbix. */
		timeline(d, a) {
			const problems = d.problems || [];
			const hosts = [];
			const add = h => { if (h && !hosts.includes(h)) hosts.push(h); };
			a.suspects.forEach(s => add(s.host));
			problems.forEach(p => p.hosts.forEach(h => add(h.host)));
			const devs = new Map(a.suspects.filter(s => s.firstDeviationAt).map(s => [s.host, ms(s.firstDeviationAt)]));
			const starts = problems.flatMap(p => p.hosts.map(h => ({host: h.host, t: ms(p.startedAt), name: p.triggerName})));
			const times = [...devs.values(), ...starts.map(p => p.t), ms(d.startedAt)];
			if (hosts.length === 0 || times.length < 2) return null;
			let min = Math.min(...times), max = Math.max(...times);
			const pad = Math.max((max - min) * 0.06, 5000);
			min -= pad; max += pad;
			const width = 720, rowH = 30, left = 110, right = 16, top = 8, plot = width - left - right;
			const height = top + hosts.length * rowH + 34;
			const x = t => left + (t - min) / (max - min) * plot;
			const root = svg('svg', {viewBox: `0 0 ${width} ${height}`, class: 'ia-timeline', role: 'img',
				'aria-label': 'Линия времени отклонений и проблем'});
			const axisY = top + hosts.length * rowH + 6;
			hosts.forEach((h, i) => {
				const y = top + i * rowH + rowH / 2;
				if (i % 2 === 0) root.append(svg('rect', {x: 0, y: y - rowH / 2, width, height: rowH, class: 'ia-tl-band'}));
				root.append(svg('text', {x: 8, y: y + 4, class: 'ia-tl-host'}, h));
				root.append(svg('line', {x1: left, x2: width - right, y1: y, y2: y, class: 'ia-tl-row'}));
				if (devs.has(h)) {
					const cx = x(devs.get(h));
					root.append(svg('line', {x1: cx, x2: width - right, y1: y, y2: y, class: 'ia-tl-span'}));
					const dot = svg('circle', {cx, cy: y, r: 6, class: 'ia-tl-dot'});
					dot.append(svg('title', {}, `${h}: отклонение ${fmtOffset(devs.get(h) - ms(d.startedAt))}`));
					root.append(dot);
				}
				starts.filter(p => p.host === h).forEach(p => {
					const px = x(p.t);
					const tri = svg('path', {d: `M${px} ${y - 7} L${px + 6} ${y + 5} L${px - 6} ${y + 5} Z`, class: 'ia-tl-problem'});
					tri.append(svg('title', {}, `${p.name}: ${fmtOffset(p.t - ms(d.startedAt))}`));
					root.append(tri);
				});
			});
			const sx = x(ms(d.startedAt));
			root.append(svg('line', {x1: sx, x2: sx, y1: top, y2: axisY, class: 'ia-tl-start'}));
			root.append(svg('line', {x1: left, x2: width - right, y1: axisY, y2: axisY, class: 'ia-tl-axis'}));
			const ticks = 5;
			for (let k = 0; k <= ticks; k++) {
				const t = min + (max - min) * k / ticks;
				root.append(svg('text', {x: x(t), y: axisY + 18, class: 'ia-tl-tick', 'text-anchor': k === 0 ? 'start' : k === ticks ? 'end' : 'middle'},
					fmtOffset(t - ms(d.startedAt))));
			}
			return el('div', {class: 'ia-section'},
				el('h3', {class: 'ia-h'}, 'Как развивался сбой'),
				el('div', {class: 'ia-legend'},
					el('span', {}, el('i', {class: 'ia-lg-dot'}), 'отклонение метрики'),
					el('span', {}, el('i', {class: 'ia-lg-tri'}), 'проблема в Zabbix'),
					el('span', {}, el('i', {class: 'ia-lg-start'}), 'начало инцидента')),
				el('div', {class: 'ia-timeline-wrap'}, root));
		}

		impactSection(impact) {
			const section = el('section', {class: 'ia-section'},
				el('h3', {class: 'ia-h'}, 'Влияние инцидента', impact.source
					? el('span', {class: 'ia-h-note'}, 'Предполагаемый источник — ', el('b', {}, impact.source)) : null));
			const unavailable = {
				NO_GRAPH: 'В разборе нет карты с подтверждёнными связями.',
				NO_SERVICE_SOURCE: 'Данных для выбора сервиса-источника недостаточно.',
				STALE_ANALYSIS: 'Состав или границы инцидента изменились. Для оценки нужен обновлённый разбор.'
			}[impact.status];
			if (unavailable) {
				section.append(el('p', {class: 'ia-muted'}, unavailable));
				return section;
			}
			if (impact.status === 'PARTIAL') {
				section.append(el('p', {class: 'ia-muted'}, 'Карта неполная. Оценка охватывает известные связи.'));
			}
			const services = impact.services;
			if (!services.length) {
				section.append(el('p', {}, 'На карте разбора у источника нет зависимых сервисов.'));
				return section;
			}
			const withProblems = services.filter(s => s.problems.length > 0).length;
			section.append(el('p', {}, `Сервисов с проблемами этого инцидента — ${withProblems} из ${services.length} зависимых.`),
				this.tableSection('impact', 'Зависимые сервисы', services.length,
					['Сервис', 'Шагов до источника', 'Проблемы Zabbix'],
					services.map(s => [el('b', {}, s.host), s.distance,
						s.problems.length ? s.problems.map(p => el('div', {}, `#${p.eventId} · ${p.triggerName}`))
							: el('span', {class: 'ia-muted'}, 'Возможное влияние по карте, проблем в инциденте нет')]), true));
			return section;
		}

		thresholdPanel(d) {
			const status = el('p', {class: 'ia-muted', role: 'status'});
			const results = el('div', {});
			const select = el('select', {class: 'ia-field', 'aria-label': 'Проблема для подбора порога',
				onchange: () => { results.replaceChildren(); status.textContent = ''; }},
				d.problems.map(p => el('option', {value: p.eventIdText || p.eventId}, p.triggerName,
					' · #', p.eventIdText || p.eventId)));
			const calculate = el('button', {type: 'button', class: 'ia-btn ia-btn-ghost ia-btn-sm', onclick: async () => {
				select.disabled = calculate.disabled = true;
				results.replaceChildren();
				status.textContent = 'Проверяю историю метрики…';
				try {
					const preview = await this.api.get('/api/trigger-tuning/events/' + encodeURIComponent(select.value));
					const p = preview.proposal;
					if (!p) {
						status.textContent = preview.message;
						return;
					}
					const e = p.estimate;
					const improved = e.incidents.filter(row => row.gainSeconds > 0).length;
					const unit = p.units ? ' ' + p.units : '';
					status.textContent = `${p.host} · ${p.metric}. Диапазон до отклонения: ${e.normalMin}…${e.normalMax}${unit} (${e.normalSamples} значений).`;
					results.append(el('p', {}, 'Сейчас ', el('code', {}, p.currentExpression),
						' → предложено ', el('code', {}, p.proposedExpression)),
						this.tableSection('threshold-evidence', `Раньше в ${improved} из ${e.incidents.length} проверенных инцидентов`,
							e.incidents.length, ['Инцидент', 'Сработал', 'При новом пороге', 'Значение при новом → при текущем пороге', 'Выигрыш'],
							e.incidents.map(row => [el('a', {href: '#incident=' + encodeURIComponent(row.incidentId),
								title: row.incidentId}, 'Событие #' + row.eventId), fmtTime(row.firedAt), fmtTime(row.proposedAt),
								`${row.valueAtProposedAlarm} → ${row.valueAtAlarm}${unit}`, fmtSpan(row.gainSeconds * 1000)]), true));
					if (this.root.dataset.canTuneTriggers !== '1') return;
					const apply = el('button', {type: 'button', class: 'ia-btn ia-btn-primary ia-btn-sm', onclick: async () => {
						if (!window.confirm(`Изменить порог триггера «${p.name}» в Zabbix?\n${p.currentExpression} → ${p.proposedExpression}`)) return;
						select.disabled = calculate.disabled = apply.disabled = true;
						try {
							await this.api.post('/api/trigger-tuning/' + encodeURIComponent(p.triggerId) + '/apply',
								{confirmed: true, version: preview.version});
							status.textContent = 'Порог изменён в Zabbix.';
						} catch (error) {
							status.textContent = error.message;
						} finally {
							select.disabled = calculate.disabled = false;
						}
					}}, 'Применить порог…');
					results.append(apply);
				} catch (error) {
					status.textContent = error.message;
				} finally {
					select.disabled = calculate.disabled = false;
				}
			}}, 'Рассчитать');
			return el('details', {class: 'ia-details', 'data-key': 'threshold-tuning'}, el('summary', {}, 'Подбор порога триггера'),
				el('div', {class: 'ia-eval-body'}, el('div', {class: 'ia-eval-controls'}, select, calculate), status, results));
		}

		problemsSection(d) {
			const problems = d.problems || [];
			if (!problems.length) return null;
			return this.tableSection('problems', 'Проблемы Zabbix в инциденте', problems.length,
				['', 'Триггер', 'Хост', 'Начало', 'Состояние'],
				problems.map(p => [
					el('span', {class: `ia-sev-dot ia-sev-bg-${p.severity}`, title: SEVERITY[p.severity]}),
					p.triggerName,
					el('span', {class: 'ia-chips'}, p.hosts.map(hostChip)),
					this.offsetCell(d, p.startedAt),
					p.resolvedAt ? pill('закрыта через ' + fmtSpan(ms(p.resolvedAt) - ms(p.startedAt)), 'ok') : pill('открыта', 'bad')]),
				true);
		}

		tableSection(key, title, count, head, rows, openByDefault) {
			if (!rows.length) return null;
			return el('details', {class: 'ia-details ia-table-section', 'data-key': key, open: openByDefault},
				el('summary', {}, title, el('span', {class: 'ia-count'}, count)),
				el('div', {class: 'ia-table-wrap'},
					el('table', {class: 'ia-table'},
						el('thead', {}, el('tr', {}, head.map(h => el('th', {}, h)))),
						el('tbody', {}, rows.map(r => el('tr', {}, r.map(c => el('td', {}, c))))))));
		}

		async reanalyze(id, button) {
			button.disabled = true;
			try {
				await this.api.post(`/api/incidents/${id}/reanalyze`);
				this.toast('Разбор запущен заново');
				setTimeout(() => this.refresh(false), 1500);
			} catch (e) {
				this.toast('Не удалось: ' + e.message, 'bad');
			} finally {
				button.disabled = false;
			}
		}

		/** Форма оценки разбора. Создаётся один раз на инцидент — автообновление её не трогает. */
		feedbackForm(id, analysis) {
			let verdict = null;
			const status = el('span', {class: 'ia-muted'});
			const source = el('select', {class: 'ia-field', name: 'actualSource'},
				el('option', {value: ''}, 'Источник не установлен'),
				[...new Set(analysis.scope)].sort().map(host => el('option', {value: host}, host)));
			const comment = el('textarea', {class: 'ia-field ia-textarea', name: 'comment', rows: 2,
				placeholder: 'Что на самом деле случилось — необязательно'});
			const submit = el('button', {type: 'submit', class: 'ia-btn ia-btn-primary', disabled: true}, 'Отправить оценку');
			const choice = el('div', {class: 'ia-segmented ia-verdict-choice'},
				[['CORRECT', '👍 Разбор верный'], ['WRONG', '👎 Неверный']].map(([v, label]) =>
					el('button', {type: 'button', 'data-verdict': v, onclick: () => {
						verdict = v;
						choice.querySelectorAll('button').forEach(b => b.classList.toggle('ia-on', b.dataset.verdict === v));
						sourceRow.hidden = v !== 'WRONG';
						submit.disabled = false;
					}}, label)));
			const sourceRow = el('label', {class: 'ia-form-row', hidden: true},
				el('span', {class: 'ia-form-label'}, 'Настоящий источник'), source);
			const form = el('form', {class: 'ia-feedback', onsubmit: async e => {
				e.preventDefault();
				if (!verdict) return;
				submit.disabled = true;
				status.textContent = 'Отправляю…';
				try {
					await this.api.post(`/api/incidents/${id}/feedback`,
						{verdict, analyzedAt: analysis.analyzedAt, actualSource: verdict === 'WRONG' ? source.value || null : null,
							comment: comment.value.trim() || null});
					source.value = '';
					comment.value = '';
					verdict = null;
					choice.querySelectorAll('button').forEach(b => b.classList.remove('ia-on'));
					sourceRow.hidden = true;
					status.textContent = '';
					this.toast('Спасибо, оценка учтена');
					this.cardKey = null;
					this.loadCard(true);
				} catch (err) {
					status.textContent = '';
					submit.disabled = false;
					this.toast('Оценка не отправлена: ' + err.message, 'bad');
				}
			}},
				el('div', {class: 'ia-feedback-head'},
					el('h3', {class: 'ia-h'}, 'Оценка разбора'),
					el('span', {class: 'ia-h-note'}, 'помогает калибровать точность')),
				choice, sourceRow,
				el('label', {class: 'ia-form-row'}, el('span', {class: 'ia-form-label'}, 'Комментарий'), comment),
				el('div', {class: 'ia-form-actions'}, submit, status));
			return form;
		}

		// ---------- заглушки ----------

		emptyState(icon, title, text) {
			return el('div', {class: 'ia-empty'}, el('div', {class: 'ia-empty-icon'}, icon),
				el('div', {class: 'ia-empty-title'}, title), text ? el('div', {class: 'ia-muted'}, text) : null);
		}

		skeletonCard() {
			return el('div', {class: 'ia-skeleton-card'},
				el('div', {class: 'ia-skeleton ia-sk-line ia-sk-w30'}),
				el('div', {class: 'ia-skeleton ia-sk-title'}),
				el('div', {class: 'ia-skeleton ia-sk-line ia-sk-w60'}),
				el('div', {class: 'ia-skeleton ia-sk-block'}),
				el('div', {class: 'ia-skeleton ia-sk-block'}));
		}
	}

	function initTriggerPreviews(root, api = new Api(root.dataset.csrf)) {
		root.querySelectorAll('button[data-preview-item]').forEach(button => {
			const path = '/api/coverage/items/' + button.dataset.previewItem;
			const result = el('div', {'aria-live': 'polite'});
			button.after(result);
			button.addEventListener('click', async () => {
				button.disabled = true;
				result.textContent = 'Проверяем историю…';
				try {
					const preview = await api.get(path + '/trigger-preview');
					result.replaceChildren();
					if (preview.reason) result.append(el('p', {}, preview.reason));
					if (preview.rule) result.append(el('p', {}, preview.rule.description, ' · Предупреждение'),
						el('code', {}, preview.rule.expression),
						el('p', {}, 'Завершённых инцидентов с отклонением за 30 дней: ' + preview.incidents));
					if (preview.week) {
						const w = preview.week;
						result.append(el('p', {}, 'За 7 дней (' + fmtTime(w.from) + ' — ' + fmtTime(w.to) +
							'): срабатываний ' + w.firings + ', измерений ' + w.samples + '.'));
						if (w.firstSample) result.append(el('p', {}, 'Доступные измерения: ' +
							fmtTime(w.firstSample) + ' — ' + fmtTime(w.lastSample) + '.'));
					}
					if (preview.rule && preview.canCreate) {
						const create = el('button', {type: 'button'}, 'Подтвердить и создать');
						create.addEventListener('click', async () => {
							create.disabled = true;
							button.disabled = true;
							try {
								const saved = await api.post(path + '/create-trigger', {confirmed: true, rule: preview.rule});
								result.textContent = 'Создан триггер #' + saved.triggerId + '.';
								button.hidden = true;
							} catch (e) {
								result.textContent = e.message;
								button.disabled = false;
							}
						});
						result.append(create);
					}
				} catch (e) {
					result.textContent = e.message;
				} finally {
					button.disabled = false;
				}
			});
		});
	}

	function boot() {
		const coverage = document.getElementById('incident-advisor-coverage');
		if (coverage) initTriggerPreviews(coverage);
		const root = document.getElementById('incident-advisor');
		if (!root) return;
		if (root.dataset.page === 'noise') new NoisyTriggersPage(root, new Api(root.dataset.csrf)).load();
		else new App(root).start();
	}

	if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
	else boot();
})();
