#!/usr/bin/env python3
"""Publish only allowlisted counters/booleans, never URLs, addresses, payloads or credentials."""
import argparse, json, re, sys
p=argparse.ArgumentParser();p.add_argument('--case',required=True,choices=['setup','single','byedpi','multi','tpws','ownmask','xraydpi','services','auto','auto-eight','reserve-wave','auto-chain','proxy','warp']);p.add_argument('--probe',action='store_true');a=p.parse_args()
text=sys.stdin.buffer.read(2_000_000).decode('utf-8',errors='replace')
if a.probe:
    try: data=json.loads(text)
    except (ValueError,TypeError): data={}
    result={'vpn':data.get('vpn') is True,'results':[]}
    for r in data.get('results',[])[:4]:
        err=str(r.get('error','')).split(':',1)[0]
        result['results'].append({k:r.get(k) if type(r.get(k)) is int else None for k in ('code','bytes','ms')})
        result['results'][-1]['error_type']=err if re.fullmatch(r'[A-Za-z]{1,60}(Exception|Error)',err) else ('present' if err else 'none')
        for field in ('request_index','run_id','started_wall_ms','started_elapsed_ms','ended_wall_ms','ended_elapsed_ms'):
            value=r.get(field)
            result['results'][-1][field]=value if type(value) is int and 0<=value<=10**15 else None
        safe_types={'SSLHandshakeException','SSLProtocolException','SSLPeerUnverifiedException','SSLException','CertificateException','CertificateExpiredException','CertificateNotYetValidException','CertPathValidatorException','CertificateParsingException','UnknownHostException','ConnectException','SocketException','SocketTimeoutException','EOFException','IOException','ProtocolException','MalformedURLException','InterruptedException','SecurityException','IllegalStateException','IllegalArgumentException','Exception','Other'}
        safe_reasons={'certificate_validation','peer_unverified','timeout','dns','connect','eof','tls_protocol','connection_reset','connection_closed','https_downgrade','redirect_policy','tls_handshake','unclassified'}
        safe_phases={'url','connect_headers','redirect','body'}
        causes=r.get('causes',[])
        if not isinstance(causes,list): causes=[]
        result['results'][-1].update({
            'failure_phase':r.get('failure_phase') if isinstance(r.get('failure_phase'),str) and r.get('failure_phase') in safe_phases else 'unknown',
            'failure_reason':r.get('failure_reason') if isinstance(r.get('failure_reason'),str) and r.get('failure_reason') in safe_reasons else 'unclassified',
            'causes':[c if isinstance(c,str) and c in safe_types else 'Other' for c in causes[:5]],
            'body_bytes_before_error':r.get('body_bytes_before_error') if type(r.get('body_bytes_before_error')) is int and 0<=r['body_bytes_before_error']<=2*1024*1024+16384 else None})
else:
    pools=re.findall(r'pool size=(\d{1,2}) ',text)
    checks=re.findall(r'check ok=(true|false) ms=(-?\d{1,8}) big=(true|false|null) yt=(true|false|null) tg=(true|false|null)',text)
    # Terminal Auto messages are classified, never printed: they may contain route names.
    actions=re.findall(r'action\[(Авто-настройка)\]: ([^\r\n]{0,2000})',text)
    def terminal(message):
        if message == 'Остановлено': return 'cancelled'
        if message.startswith('Сеть изменилась:'): return 'network_changed'
        if message.startswith('Сравнение прервано:'): return 'comparison_interrupted'
        if message.startswith('Авто: рабочих серверов нет'): return 'no_verified_server'
        if message.startswith(('Первый HTTPS-маршрут найден', 'Запасной маршрут найден', 'VPN подключается;', 'Авто: выбрано')): return 'connection_requested'
        return 'other'
    # Producer and parser both allowlist values. No exception message/route is copied.
    safe_types={'IllegalStateException','IllegalArgumentException','IOException','FileNotFoundException','BindException','SocketException','SocketTimeoutException','UnknownHostException','CancellationException','TimeoutCancellationException','SecurityException','NullPointerException','OutOfMemoryError','RuntimeException','Exception','Other'}
    safe_phases={'init','selection','dpi','config','core','tun','notification','action','chain_check'}
    safe_codes={'bind','address_in_use','file_limit','permission','dpi_missing','chain_unconfirmed','chain_not_applied','core_not_running','unclassified'}
    safe_files={'TunnelService.kt','Actions.kt','XrayCore.kt','DpiSet.kt','DpiProxy.kt','Tester.kt','RuntimeChainE2E.kt','AutoChainRunner.kt','XrayConfigBuilder.kt','Store.kt'}
    failures=[]
    for scope,phase,kind,code,origin,causes in re.findall(r'failure scope=(\S+) phase=(\S+) type=(\S+) code=(\S+) origin=(\S+) causes=(\S+)',text)[-3:]:
        file,_,line=origin.partition(':')
        failures.append({'scope':scope if scope in {'connect','action','chain'} else 'unknown',
            'phase':phase if phase in safe_phases else 'unknown','type':kind if kind in safe_types else 'Other',
            'code':code if code in safe_codes else 'unclassified',
            'origin':origin if file in safe_files and line.isdecimal() and 1<=int(line)<=100000 else 'unknown',
            'causes':[c if c in safe_types else 'Other' for c in causes.split(',')[:5]]})
    service_events=re.findall(r'service command=(start|stop|pause|sticky|chain) state=(IDLE|CONNECTING|CONNECTED|ERROR)\b',text)[-6:]
    teardown_events=re.findall(r'teardown state=(IDLE|CONNECTING|CONNECTED|ERROR) keepTun=(true|false) reason=(restart|stop|error)\b',text)[-6:]
    core_events=re.findall(r'core instance=([0-9]{1,10}) role=(vpn|test|test1|speed|auto-chain|other) event=(start_begin|start_return|start_throw|stop_begin|stop_return|stop_throw) wall_ms=([0-9]{1,15}) elapsed_ms=([0-9]{1,15})(?=\s|$)',text)[-24:]
    probe_events=re.findall(r'probe run=([0-9]{1,10}) request=([0-9]{1,2}) event=(begin|complete|error) phase=(url|connect_headers|redirect|body|other) wall_ms=([0-9]{1,15}) elapsed_ms=([0-9]{1,15})(?=\s|$)',text)[-12:]
    handoff_deltas=re.findall(r'handoff delta handle=(true|false) profile=(true|false) path=(true|false) presence=(true|false) state=(IDLE|CONNECTING|CONNECTED|ERROR)(?=\s|$)',text)[-12:]
    soft_origins=re.findall(r'soft reconnect origin=(CHAIN_E2E|SAFE_RETRY|YOUTUBE_REPAIR|CHAIN_REPAIR|APP_REPAIR|CHAIN_SCOUT|SERVICE_ROUTES|MAINTENANCE|SPEED_COMPARISON|OPTIMIZE|TELEGRAM_REPAIR|AUTO_RESCUE|HEAL|HANDOFF|UNKNOWN) state=(IDLE|CONNECTING|CONNECTED|ERROR)(?=\s|$)',text)[-12:]
    recovery_requests=re.findall(r'recovery request=(connect_failure|required_service|watchdog|heal)(?=\s|$)',text)[-8:]
    recovery_applied=re.findall(r'recovery applied awaiting_verification=(true|false)(?=\s|$)',text)[-8:]
    standby_passes=re.findall(r'standby wave=([0-9]{1,15}) pass=([1-3]) before=([0-9]{1,3}) after=([0-9]{1,3}) start=([0-9]{1,15}) end=([0-9]{1,15})(?=\s|$)',text)[-12:]
    required_failures=re.findall(r'recovery request=required_service telegram=(true|false) stability=(true|false) voice=(true|false) discord=(true|false) youtube=(true|false) instagram=(true|false)(?=\s|$)',text)[-8:]
    stability_reasons=re.findall(r'stability_reason=(STABILITY_RESPONSE_FAILED|STABILITY_SPREAD|STABILITY_LATENCY|STABILITY_INCOMPLETE|OTHER)(?=\s|$)',text)[-8:]
    # Fixed-shape optimizer outcomes only: enough to distinguish an unproven pool from
    # a skipped or failed pass without exposing server names or exception messages.
    optimize_results=re.findall(r'optimize result=(true|false|error [A-Za-z]{1,50}) dead_selected=(true|false) good_selected=([0-9]{1,3})(?=\s|$)',text)[-3:]
    safe_optimize_errors={'BusyTimeout','IllegalStateException','IllegalArgumentException','IOException','CancellationException','TimeoutCancellationException','RuntimeException','Exception'}
    optimize_results=[[v if not v.startswith('error ') else ('error '+v[6:] if v[6:] in safe_optimize_errors else 'error Other'),dead,int(good)] for v,dead,good in optimize_results]
    optimize_exits=re.findall(r'optimize exit=(context_or_policy|network_unknown|optional_power_or_empty|repair_or_upgrade_applied|deep_power_changed|completed) changed=(true|false)(?=\s|$)',text)[-3:]
    optimize_samples=re.findall(r'optimize sampled candidates=([0-9]{1,3}) working=([0-9]{1,3}) selected_working=([0-9]{1,3}) deep=(true|false)(?=\s|$)',text)[-3:]
    result={'standby_passes':[[int(v) for v in row] for row in standby_passes],'stability_deferred_count':min(text.count('stability recovery=deferred'),100000),'stability_reasons':stability_reasons,'recovery_requests':recovery_requests,'recovery_applied':recovery_applied,'required_failures':required_failures,'soft_reconnect_origins':soft_origins,'restored_count':min(text.count('fixture activity restored'),100000),'handoff_deltas':handoff_deltas,'core_events':core_events,'probe_events':probe_events,'failures':failures,'service_events':service_events,'teardown_events':teardown_events,
            'optimize_results':optimize_results,'optimize_exits':optimize_exits,'optimize_samples':optimize_samples,
            'optimize_skips':re.findall(r'optimize skipped=(power|foreground_busy|disabled)\b',text)[-3:],
            'optimize_power_categories':re.findall(r'optimize skipped=power category=(thermal|call|charging|eco|memory|gaming|saver|battery|prediction|pause|data_saver|metered|screen|charge_only|traffic|lag|other)(?=\s|$)',text)[-3:],
            'auto_ready_blocked':re.findall(r'auto ready_blocked=(network_changed|cancelled)\b',text)[-3:],
            'start_callers':re.findall(r'start request caller=((?:MainActivity|Actions|Assistant|BootReceiver|VpnWidget|ToggleTileService)\.kt:[0-9]{1,6}|unknown)(?=\s|$)',text)[-4:],
            'maintenance_events':re.findall(r'maintenance (queued|applying=soft)\b',text)[-4:],
            'auto_terminal_states':[terminal(message) for _,message in actions[-3:]],
            'last_pool_sizes' :pools[-4:],'last_checks':checks[-2:],
            'connect_failed_count':text.count('connect failed:'),
            'fatal_exception_count':text.count('FATAL EXCEPTION'),
            'background_failure_count':text.count('background job failed'),
            'auto_chain_failure_count':text.count('auto-chain-e2e FAIL'),
            'auto_chain_applied_count':text.count('auto-chain-e2e applied='),
            'reload_states':re.findall(r'fixture state mode=(AUTO|SERVERS|BYEDPI|HYBRID) servers=(\d{1,4}) selected=(\d{1,4})',text)[-3:],
            'vpn_permission_required':re.findall(r'fixture connect permission=(true|false)',text)[-3:],
            'exception_types':sorted(set(re.findall(r'\b([A-Za-z]{1,50}(?:Exception|Error))(?=[:\s])',text)) & {'IOException','IllegalStateException','IllegalArgumentException','SSLHandshakeException','SSLPeerUnverifiedException','SocketTimeoutException','ConnectException','UnknownHostException','CancellationException','TimeoutCancellationException','SecurityException','NullPointerException','OutOfMemoryError','RuntimeException'})}
print('::notice title=E2E bounded '+a.case+'::'+json.dumps(result,separators=(',',':')))
