import concurrent.futures
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import traceback
import urllib.parse

ROOT = Path(__file__).parent
sys.path.insert(0, str(ROOT))
import run as util

api = util.api
groups = json.loads((ROOT / "topologies.json").read_text())

def fault(host, kind, seconds, **params):
    return {"host":host,"kind":kind,"seconds":seconds,"params":params}
def case(label, *faults, intent="trigger-backed", **options):
    return {"label":label,"faults":faults,"intent":intent,**options}

matrix = {
"a":[
 case("5xx у листа",fault("database","ERRORS_5XX",85,rate=.75)),
 case("Локальные 4xx на входе",fault("gateway","ERRORS_4XX",80,rate=.8)),
 case("Задержка в середине графа",fault("payments","LATENCY",90,delayMs=1200)),
 case("Короткая недоступность листа",fault("database","UNAVAILABLE",65)),
 case("Короткий сильный всплеск 5xx",fault("orders","ERRORS_5XX",24,rate=1),intent="short"),
 case("Задержка ниже порога",fault("database","LATENCY",60,delayMs=120),intent="control"),
 case("Таймаут у промежуточного сервиса",fault("payments","HANG",80,delayMs=2200)),
 case("Пограничная доля 5xx при повышенном трафике",fault("gateway","ERRORS_5XX",88,rate=.12),
      intent="threshold-probe",traffic={"gateway":20}),
 case("Два эпизода одного сбоя с паузой",fault("orders","ERRORS_5XX",34,rate=.85),
      fault("orders","ERRORS_5XX",34,rate=.85),intent="repeat",gap=35),
 case("Локальный поток ошибок без отказа",fault("payments","LOG_FLOOD",55,intensity=8),intent="coverage"),
],
"b":[
 case("5xx у листа с другим именем",fault("gateway","ERRORS_5XX",85,rate=.75)),
 case("Локальные 4xx на входе с другой ролью",fault("database","ERRORS_4XX",80,rate=.8)),
 case("Задержка в середине цепочки",fault("orders","LATENCY",90,delayMs=1200)),
 case("Короткая недоступность листа",fault("gateway","UNAVAILABLE",65)),
 case("Короткий всплеск 5xx в цепочке",fault("payments","ERRORS_5XX",24,rate=1),intent="short"),
 case("Задержка листа ниже порога",fault("gateway","LATENCY",60,delayMs=120),intent="control"),
 case("Таймаут у промежуточного сервиса",fault("orders","HANG",80,delayMs=2200)),
 case("Пограничные 5xx при редких запросах",fault("database","ERRORS_5XX",88,rate=.12),
      intent="threshold-probe",traffic={"database":3}),
 case("Два эпизода с одинаковым шаблоном",fault("payments","ERRORS_5XX",34,rate=.85),
      fault("payments","ERRORS_5XX",34,rate=.85),intent="repeat",gap=35),
 case("Независимые признаки на обоих концах цепочки",fault("database","ERRORS_4XX",78,rate=.85),
      fault("gateway","UNAVAILABLE",78),intent="multi",parallel=True),
],
"c":[
 case("5xx общей зависимости без ручных рёбер",fault("gateway","ERRORS_5XX",85,rate=.75)),
 case("Локальные 4xx у одного из клиентов",fault("orders","ERRORS_4XX",80,rate=.8)),
 case("Задержка у одного из клиентов",fault("payments","LATENCY",90,delayMs=1200)),
 case("Короткая недоступность общей зависимости",fault("gateway","UNAVAILABLE",65)),
 case("Короткий сильный всплеск 5xx клиента",fault("payments","ERRORS_5XX",24,rate=1),intent="short"),
 case("Задержка общей зависимости ниже порога",fault("gateway","LATENCY",60,delayMs=120),intent="control"),
 case("Таймаут общей зависимости у двух клиентов",fault("gateway","HANG",80,delayMs=2200)),
 case("Общая зависимость недоступна с отключёнными метриками и логами",fault("gateway","UNAVAILABLE",80),
      intent="missing-telemetry",suppressTelemetry="gateway"),
 case("Два эпизода одного клиента",fault("orders","ERRORS_5XX",34,rate=.85),
      fault("orders","ERRORS_5XX",34,rate=.85),intent="repeat",gap=35),
 case("Два одновременных сбоя в отдельных компонентах",fault("payments","ERRORS_5XX",78,rate=.8),
      fault("database","ERRORS_4XX",78,rate=.85),intent="multi",parallel=True),
]}

def save(file, value):
    out=ROOT/file
    tmp=out.with_suffix(".tmp")
    tmp.write_text(json.dumps(value,ensure_ascii=False,indent=2))
    tmp.replace(out)

def compose(key,*args,**kwargs):
    return subprocess.run(["docker","compose","-f",str(ROOT/f"compose-{key}.json"),"--profile","stand",*args],
                          check=True,**kwargs)

def activate_ports(g):
    api.STAND=f"http://127.0.0.1:{g['ports']['gateway']}"
    api.ZABBIX=f"http://127.0.0.1:{g['ports']['zabbix-web']}"
    api.ADVISOR=f"http://127.0.0.1:{g['ports']['advisor']}"
    api.UI_TOKEN="dev-ui-token"

def change_traffic(host,rps):
    return api.http("PUT",api.STAND+"/chaos/traffic?"+urllib.parse.urlencode({"target":host}),{"rps":rps})

def host_records(auth):
    return api.zabbix("host.get",{"filter":{"host":sorted(util.TARGETS)},"output":["hostid","host"],
            "selectTags":["tag","value"]},auth)

def relevant_items(auth,host):
    rec=next(r for r in host_records(auth) if r["host"]==host)
    return [i for i in api.zabbix("item.get",{"hostids":[rec["hostid"]],
            "output":["itemid","key_","status","value_type"]},auth)
            if i["key_"]=="testserver.status" or i["key_"].startswith("log[")]

def telemetry_history(auth,host,start,end):
    rec=next(r for r in host_records(auth) if r["host"]==host)
    items=api.zabbix("item.get",{"hostids":[rec["hostid"]],"output":["itemid","key_","value_type"]},auth)
    results={}
    for i in items:
        if i["key_"].startswith("testserver.") or i["key_"].startswith("log["):
            results[i["key_"]]=int(api.zabbix("history.get",{"history":int(i["value_type"]),
                "itemids":[i["itemid"]],"time_from":int(start)+1,"time_till":int(end)-1,"countOutput":True},auth))
    return results

def set_items(auth,items,disable):
    for i in items:
        api.zabbix("item.update",{"itemid":i["itemid"],"status":1 if disable else int(i["status"])},auth)

def reload_config(key):
    compose(key,"exec","-T","zabbix-server","zabbix_server","-R","config_cache_reload",
            stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
    time.sleep(8)

def one(number,key,c,auth,triggers,runid):
    util.wait("Recovery of previous case",lambda:util.normal(util.statuses()) and util.triggers_clear(auth,triggers),300)
    traffic={host:util.statuses()[host]["trafficRps"] for host in c.get("traffic",{})}
    hidden=c.get("suppressTelemetry")
    items=relevant_items(auth,hidden) if hidden else []
    before={r["id"] for r in api.advisor("/api/incidents?limit=1000")}
    if hidden:
        assert len(items)==2, items
        set_items(auth,items,True)
        reload_config(key)
    for h,v in c.get("traffic",{}).items():
        change_traffic(h,v)
    started=time.time()
    run_case=f"{runid}-{number:02}"
    result={"case":number,"group":key,"config":c,"scenarioId":run_case,
            "startedAt":util.utc(started),"samples":[],"applied":[]}
    print(f"START {number:02} {key} {util.utc(started)} {c['label']}",flush=True)
    try:
        def apply(pair):
            idx, f=pair
            params={"type":f["kind"],"durationSeconds":f["seconds"],"scenarioId":run_case,**f["params"]}
            return api.http("POST",api.STAND+"/chaos/scenario?"+urllib.parse.urlencode({"target":f["host"]}),params)
        def advance(until):
            while time.time()<until:
                try:
                    result["samples"].append({"at":util.utc(),"services":util.compact(util.statuses())})
                except (OSError,ValueError) as e:
                    result["samples"].append({"at":util.utc(),"error":str(e)})
                save("active.json",result)
                time.sleep(max(0,min(10,until-time.time())))
        pair=list(enumerate(c["faults"]))
        if c.get("parallel"):
            with concurrent.futures.ThreadPoolExecutor(max_workers=len(pair)) as ex:
                result["applied"]=list(ex.map(apply,pair))
            advance(started+max(f["seconds"] for f in c["faults"]))
        else:
            for index,f in pair:
                at=time.time()
                result["applied"].append(apply((index,f)))
                advance(at + f["seconds"] + (c.get("gap",0) if index+1<len(pair) else 0))
        end_fault=time.time()
        result["faultEndedAt"]=util.utc(end_fault)
        if hidden:
            result["zabbixTelemetryDuringFault"]=telemetry_history(auth,hidden,started,end_fault)
        # Keep the telemetry suppression in place while the episode closes. The health item remains enabled.
        for h,v in traffic.items():
            change_traffic(h,v)
        processed=False
        while time.time() < end_fault+215:
            try:
                through=time.time()
                zrows=util.events(auth,triggers,started,through)
                matches=util.incidents(before,started,through,zrows)
                event_ids={str(e["eventid"]) for e in zrows}
                attached={str(p["eventId"]) for m in matches for p in m["details"]["problems"]}
                processed=event_ids <= attached and all(m["summary"]["analysisStatus"] in {"DONE","FAILED"} for m in matches)
                if (through>=end_fault+65 and processed and util.normal(util.statuses())
                        and util.triggers_clear(auth,triggers)):
                    break
            except (OSError,RuntimeError,ValueError):
                pass
            time.sleep(7)
        through=time.time()
        result["endedAt"]=util.utc(through)
        result["events"]=util.events(auth,triggers,started,through)
        result["incidents"]=util.incidents(before,started,through,result["events"])
        result["fullyProcessed"]=processed
        result["cleanRecovery"]=util.normal(util.statuses()) and util.triggers_clear(auth,triggers)
        try:
            result["evaluation"]=api.advisor("/api/evaluation?"+urllib.parse.urlencode({"scenarioId":run_case}))
        except (OSError,ValueError) as error:
            result["evaluationError"]=str(error)
        return result
    finally:
        if items:
            set_items(auth,items,False)
            reload_config(key)
        for h,v in traffic.items():
            if util.statuses()[h]["trafficRps"]!=v:
                change_traffic(h,v)

def check_group(key, g, auth):
    rows=util.statuses()
    observed={h:row.get("downstream",[]) for h,row in rows.items()}
    assert observed == g["map"], (observed,g["map"])
    assert {h:row["trafficRps"] for h,row in rows.items()} == {h:g["rps"].get(h,0) for h in g["map"]}
    tags={h["host"]:[t["value"] for t in h["tags"] if t["tag"]=="depends_on"] for h in host_records(auth)}
    expected={h:[",".join(v)] if g["configured"] and v else [] for h,v in g["map"].items()}
    assert tags==expected, (tags,expected)
    return {"downstream":observed,"hostTags":tags,"traffic":g["rps"]}

def main():
    save("cases.json",matrix)
    runid="eval30-"+time.strftime("%Y%m%d-%H%M%S",time.gmtime())
    subset=sys.argv[1:] or list(groups)
    snapshots=json.loads((ROOT/"results.json").read_text()) if (ROOT/"results.json").exists() else []
    for key in subset:
        g=groups[key]
        activate_ports(g)
        print(f"SETUP {key} {g['label']}",flush=True)
        if key!="a":
            compose(key,"up","-d","--no-build")
        info=util.wait("Advisor and Zabbix ready",lambda: api.advisor("/api/info").get("zabbixVersion")
                and api.advisor("/api/info"),450)
        auth=util.wait("Zabbix login",lambda: api.zabbix("user.login",{"username":"Admin","password":"zabbix"}),100)
        t=util.wait("Four monitored hosts",lambda:util.trigger_ids(auth),120)
        util.wait("Healthy stand",lambda:util.normal(util.statuses()) and util.triggers_clear(auth,t),240)
        actual=check_group(key,g,auth)
        save(f"run-{key}.json",{"topology":actual,"info":info,"at":util.utc(),"runId":runid})
        print(f"WARMUP {key} 6 min",flush=True)
        since=time.time()
        while time.time()-since<360:
            if not util.normal(util.statuses()) or not util.triggers_clear(auth,t):
                since=time.time()
            time.sleep(10)
        for number,c in enumerate(matrix[key],start=1+list(groups).index(key)*10):
            if any(r["case"]==number for r in snapshots):
                continue
            try:
                r=one(number,key,c,auth,t,runid)
                snapshots.append(r)
                save("results.json",snapshots)
                tops=[(i["summary"]["analysisStatus"],i["summary"]["topSuspect"]) for i in r["incidents"]]
                print(f"END {number:02} {util.utc()} events={len(r['events'])} analyses={tops}",flush=True)
            except Exception:
                save("interrupted.json",{"case":number,"group":key,"at":util.utc(),"error":traceback.format_exc()})
                raise
        # Preserve evidence and free resources before the next topology.
        if key!=subset[-1]:
            compose(key,"stop","--timeout","15")
    print(f"FINISHED {runid} ({len(snapshots)} cases)",flush=True)

if __name__=="__main__":
    main()
