import json
import sys
import time
from pathlib import Path

root = Path(__file__).parent
old = root
sys.path.insert(0, str(old))
import run30 as runner

runner.ROOT = root
group = dict(map={'gateway':['database'], 'database':['payments'], 'orders':['payments'], 'payments':[]},
             rps={'gateway':8, 'orders':7}, configured=False,
             ports={'gateway':18490, 'advisor':18495, 'zabbix-web':18470})
case, fault = runner.case, runner.fault
cases = [
    case('5xx общей зависимости', fault('payments', 'ERRORS_5XX', 85, rate=.75)),
    case('4xx на входе', fault('gateway', 'ERRORS_4XX', 80, rate=.80)),
    case('Задержка промежуточного узла', fault('database', 'LATENCY', 90, delayMs=1200)),
    case('Общая зависимость недоступна с отключёнными метриками и логами',
         fault('payments', 'UNAVAILABLE', 80), intent='missing-telemetry', suppressTelemetry='payments'),
    case('Два самостоятельных локальных сбоя', fault('orders', 'ERRORS_4XX', 80, rate=.85),
         fault('gateway', 'ERRORS_4XX', 80, rate=.85), intent='multi', parallel=True),
    case('Задержка ниже порога', fault('payments', 'LATENCY', 60, delayMs=120), intent='control'),
]
runner.save('manifest.json', {'topology':group, 'cases':cases})
cfg = json.loads((root / 'compose-base.json').read_text())
cfg['name'] = 'advisor-121-holdout'
for resource in ('networks', 'volumes'):
    for spec in cfg[resource].values():
        spec.pop('name', None)
for role, port in group['ports'].items():
    cfg['services'][role]['ports'][0]['published'] = str(port)
    cfg['services'][role]['ports'][0]['host_ip'] = '127.0.0.1'
for host, edges in group['map'].items():
    env = cfg['services'][host]['environment']
    env['TESTSERVER_DOWNSTREAM'] = ','.join(edges)
    env['TESTSERVER_TRAFFIC_RPS'] = str(group['rps'].get(host,0))
    env['SPRING_APPLICATION_JSON'] = json.dumps({
        'logging': {'level': {'ru.itmo.testserver.chaos.ChaosService': 'ERROR'}}
    })
cfg['services']['advisor']['image'] = 'advisor-121-holdout-advisor:local'
setup = cfg['services']['setup']
setup['environment']['EVAL_STAND_TOPOLOGY'] = json.dumps({h:[] for h in group['map']})
setup['command'] = ['python', '-u', '-c', "import json, os, sys; sys.path.insert(0, '/setup'); "
                    "import setup; setup.STAND = json.loads(os.environ['EVAL_STAND_TOPOLOGY']); setup.main()"]
runner.save('compose-d.json', cfg)
if sys.argv[1:] == ['--prepare']:
    sys.exit(0)

runner.activate_ports(group)
runner.compose('d','up','-d','--no-build')
u, api = runner.util, runner.api
info = u.wait('Advisor and Zabbix ready', lambda: api.advisor('/api/info').get('zabbixVersion') and api.advisor('/api/info'), 450)
auth = u.wait('Zabbix login', lambda: api.zabbix('user.login', {'username':'Admin','password':'zabbix'}), 120)
triggers = u.wait('Four monitored hosts', lambda: u.trigger_ids(auth), 120)
u.wait('Healthy stand', lambda: u.normal(u.statuses()) and u.triggers_clear(auth,triggers), 240)
topology = runner.check_group('d',group,auth)
runid = 'eval121-' + time.strftime('%Y%m%d-%H%M%S',time.gmtime())
runner.save('run-d.json',{'topology':topology,'info':info,'at':u.utc(),'runId':runid})
print('WARMUP D', flush=True)
since = time.monotonic()
while time.monotonic() - since < 360:
    if not u.normal(u.statuses()) or not u.triggers_clear(auth,triggers):
        since = time.monotonic()
    time.sleep(10)
results = []
for number, config in enumerate(cases,1):
    r = runner.one(number,'d',config,auth,triggers,runid)
    results.append(r)
    runner.save('results.json',results)
    print('END',number,[(i['summary']['analysisStatus'],i['summary']['topSuspect']) for i in r['incidents']], flush=True)
