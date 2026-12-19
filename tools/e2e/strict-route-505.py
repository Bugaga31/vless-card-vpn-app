"""One-device integration check. Local authenticated VLESS/TLS, separate Android UID.
The server only forwards HTTPS to public test and DoH addresses. No personal URLs or keys.
"""
import json
import hashlib
import socket
import contextlib
import re
import xml.etree.ElementTree as ET
from pathlib import Path
import ssl
import subprocess
import tempfile
import time
import uuid

APP = 'com.vlesscardvpn'
PROBE = APP + '.netprobe'
TESTS = ['1.0.0.1', '1.1.1.1']


def adb(*args, check=True, data=None):
    return subprocess.run(['adb', *args], input=data, capture_output=True, timeout=100, check=check).stdout.decode(errors='replace')


def visible(label, tap=False):
    for _ in range(10):
        adb('shell','uiautomator','dump','/sdcard/controls.xml',check=False)
        try:
            root=ET.fromstring(adb('exec-out','cat','/sdcard/controls.xml',check=False))
        except ET.ParseError:
            continue
        for item in root.iter('node'):
            if label not in item.get('text','').splitlines(): continue
            x,y,r,b=map(int,re.findall(r'\d+',item.attrib['bounds']))
            if r<=x or b<=y: continue
            if tap:
                start=time.monotonic()
                adb('shell','input','tap',str((x+r)//2),str((y+b)//2))
                return start
            return
        time.sleep(1)
    if 'root' in locals():
        print('Foreground packages:', sorted({n.get('package','') for n in root.iter('node')})[:4])
    raise RuntimeError('Missing control '+label)


def events():
    return adb('logcat','-d','-s','E2E:I')


def run(root):
    key, cert = root/'k.pem', root/'c.pem'
    subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-days','1',
                    '-keyout',str(key),'-out',str(cert),'-subj','/CN=node.test',
                    '-addext','subjectAltName=DNS:node.test'], capture_output=True, check=True)
    identity = str(uuid.uuid4())
    access = root/'access.log'
    server = {
        'log': {'loglevel':'warning', 'access':str(access)},
        'inbounds':[{'listen':'127.0.0.1', 'port':8444, 'protocol':'vless',
                     'settings':{'clients':[{'id':identity,'email':'fixture'}],'decryption':'none'},
                     'streamSettings':{'network':'tcp','security':'tls',
                                       'tlsSettings':{'certificates':[{'certificateFile':str(cert),'keyFile':str(key)}]}}}],
        'outbounds':[{'protocol':'blackhole','tag':'block'}, {'protocol':'freedom','tag':'test'}],
        'routing':{'rules':[{'ip':TESTS+['8.8.8.8','9.9.9.9'],'network':'tcp','port':443,'outboundTag':'test'}]}
    }
    # Same isolated machine, four separately authenticated endpoints, no catalogue access.
    nodes=[]
    inbound=server['inbounds'][0]
    server['inbounds']=[]
    for n in range(4):
        sid=str(uuid.uuid4())
        node=json.loads(json.dumps(inbound))
        node['settings']['clients']=[{'id':sid,'email':'fixture'+str(n)}]
        node['port']=8444+n
        server['inbounds'].append(node)
        nodes.append({'name':'fixture'+str(n),'protocol':'vless','security':'tls','sni':'node.test',
                      'address':'10.0.2.2','port':8444+n,'secret':sid,'source':'manual'})
    config = root/'host.json'
    config.write_text(json.dumps(server))
    proc = subprocess.Popen(['/tmp/xray/xray','run','-c',str(config)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    try:
        pin = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
        state = {'servers':[dict(node,pcs=pin) for node in nodes], 'states':{}, 'settings':{
                     'rev':85,'mode':'AUTO','autoChecks':[],'tunnelOnly':True,'ruWhitelist':True,'ruAllDirect':True,
                     'autoUpdateSubs':False,'autoOptimize':False,'autoHeal':True,'autoChainSearch':False,
                     'subscriptions':[],'lastSubRefresh':4102444800000,'welcomeSound':False,
                     'testUrl':'https://1.1.1.1/cdn-cgi/trace'}}
        adb('install','-g','app/build/outputs/apk/debug/app-debug.apk')
        adb('install','-t','vpn-test-probe/build/outputs/apk/debug/vpn-test-probe-debug.apk')
        assert proc.poll() is None, 'fixture failed to start'
        def boot(items):
            adb('shell','am','force-stop',APP)
            assert 'Success' in adb('shell','pm','clear',APP)
            # pm clear revokes the grant from install -g on Android 14.
            adb('shell','pm','grant',APP,'android.permission.POST_NOTIFICATIONS')
            adb('shell','appops','set',APP,'ACTIVATE_VPN','allow')
            adb('shell','run-as',APP,'mkdir','-p','files','shared_prefs')
            initial=dict(state,servers=items)
            adb('shell','-T','run-as',APP,'sh','-c',"'cat > files/state.json'",data=json.dumps(initial).encode())
            assert 'fixture' in adb('shell','run-as',APP,'cat','files/state.json')
            adb('logcat','-c')
            adb('shell','am','start','-W','-n',APP+'/.MainActivity','--ez','e2e_reload','true')
            visible('Подключить')
            assert f'mode=AUTO servers={len(items)} selected=0' in events(), 'unexpected initial profile'
        def wait_event(marker,until):
            while time.monotonic()<until:
                lines=events()
                if marker in lines: return lines
                time.sleep(.15)
            raise RuntimeError('No event in startup budget: '+marker)
        def disconnect():
            visible('Отключить',tap=True)
            visible('Подключить')

        # One outage, one automatic retry. Restore the exact same four nodes only
        # after a complete miss, without tapping again or changing the catalogue.
        proc.terminate()
        proc.wait(timeout=10)
        boot(state['servers'])
        start=visible('Подключить',tap=True)
        wait_event('startup wait=BACKOFF',start+35)
        assert 'socks port=' not in events(), 'offline catalogue was accepted'
        restored=time.monotonic()
        proc=subprocess.Popen(['/tmp/xray/xray','run','-c',str(config)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        wait_event('check ok=true',restored+32)
        print('PASS automatic recovery after catalogue outage, ms from restore',round(1000*(time.monotonic()-restored)))
        disconnect()

        # Bound but non-listening sockets reject connections. Two listen without
        # replying to TLS. The four healthy nodes are appended after those 26.
        with contextlib.ExitStack() as stack:
            bad=[]
            for n in range(26):
                sock=stack.enter_context(socket.socket(socket.AF_INET,socket.SOCK_STREAM))
                sock.bind(('127.0.0.1',0))
                if n>=24: sock.listen(16)
                bad.append(dict(state['servers'][0],name='offline'+str(n),port=sock.getsockname()[1],secret=str(uuid.uuid4())))
            boot(bad+state['servers'])
            start=visible('Подключить',tap=True)
            data=wait_event('check ok=true',start+35)
            assert 'startup hints pool=' in data and 'auto handoff selected=1 committed=true' in data
            print('PASS 24 refused + 2 stalled + 4 healthy, live VPN ms',round(1000*(time.monotonic()-start)))
            for line in data.splitlines():
                if 'startup hints pool=' in line: print(line[:155])
            disconnect()

        boot(state['servers'])
        # The timing below starts at the input dispatch, not at UI discovery.
        start=visible('Подключить',tap=True)
        for _ in range(200):
            logs = adb('logcat','-d','-s','E2E:I')
            assert 'connect failed' not in logs, 'VPN connection failed'
            if 'socks port=' in logs and 'auth=true' in logs:
                break
            time.sleep(.2)
        else:
            raise RuntimeError('No authenticated local VPN listener')
        print('PASS one tap to authenticated listener, observed ms',round(1000*(time.monotonic()-start)))
        assert 'auto handoff selected=1 committed=true' in logs
        for _ in range(75):
            if 'check ok=true' in events(): break
            time.sleep(.5)
        else: raise RuntimeError('Live HTTPS and DNS did not pass')
        print('PASS one tap to live HTTPS and DNS, observed ms',round(1000*(time.monotonic()-start)))
        # Allow the real 60 s retry on a noisy link. Two consistent samples remain mandatory.
        for _ in range(240):
            if 'alternate mask verified' in events(): break
            time.sleep(.5)
        log=events()
        if 'alternate mask verified' not in log:
            raise RuntimeError('Spare mask did not pass repeated checks')
        visible('Резервы · 3 из 3')
        print('PASS three warm endpoints visible, observed ms',round(1000*(time.monotonic()-start)))
        visible('Запасная маскировка готова')
        # The public endpoint's delay is variable. A warning on excessive spread is required.
        # Verify the displayed judgement against the recorded samples rather than demanding green.
        for _ in range(60):
            series=re.findall(r'vpn series replies=3 stable=(true|false) ms=(\d+) dns=true spread=(\d+)',events())
            if series and (series[-1][0]=='true' or len(series)>=3): break
            time.sleep(.5)
        assert series, 'No complete sequence of three HTTPS and DNS responses'
        verdict=series[-1][0]
        visible('Связь стабильна' if verdict=='true' else 'Связь нестабильна')
        print('PASS mandatory HTTPS + DNS series, measured stability:',verdict,'spread ms:',series[-1][2])
        screen=subprocess.check_output(['adb','exec-out','screencap','-p'],timeout=30)
        assert screen.startswith(b'\x89PNG')
        Path('connected.png').write_bytes(screen)
        print('PASS spare mask confirmed separately from the servers')
        assert events().count('socks port=') == 1, 'prep replaced the active route'
        before = access.read_text() if access.exists() else ''
        adb('shell','am','start','-n',PROBE+'/.ProbeActivity','--es','tag','strict','--es','urls',
            ','.join('https://'+ip+'/cdn-cgi/trace' for ip in TESTS))
        for _ in range(100):
            result = adb('shell','run-as',PROBE,'cat','files/result.json',check=False)
            if result.startswith('{') and result.rstrip().endswith('}'):
                break
            time.sleep(1)
        else:
            raise RuntimeError('Missing test application result')
        report = json.loads(result)
        seen = access.read_text()[len(before):]
        print('VPN transport:', report.get('vpn'), 'HTTPS status and byte count:',
              [(r.get('code'),r.get('bytes')) for r in report.get('results',[])])
        assert report.get('vpn'), 'helper did not have Android VPN transport'
        assert any(r.get('code')==200 and r.get('bytes', 0)>0 and
                   any('email: fixture' in line and ip+':443' in line and 'test' in line
                       for line in seen.splitlines()) for ip,r in zip(TESTS,report['results'])), 'no authenticated HTTPS transfer'
        print('PASS independent UID → Android VPN → Xray → authenticated VLESS/TLS → HTTPS body')
        adb('shell','am','start','-W','-n',APP+'/.MainActivity')
        visible('Отключить',tap=True)
        visible('Подключить')
        for line in events().splitlines():
            if any(k in line for k in ('alternate mask ', 'standby prepared count=', 'vpn series replies=')):
                print(line[:155])
        adb('logcat','-c')
        start=visible('Подключить',tap=True)
        for _ in range(150):
            logs=events()
            if 'socks port=' in logs and 'auth=true' in logs: break
            time.sleep(.1)
        else: raise RuntimeError('Warm reconnect failed')
        assert 'auto warm proof accepted' in logs, 'warm proof was not reused'
        print('PASS warm tap to authenticated listener, observed ms',round(1000*(time.monotonic()-start)))
        # The first short probe may be followed by the full recovery and DNS budgets.
        deadline=time.monotonic()+48
        while time.monotonic()<deadline:
            if 'check ok=true' in events(): break
            time.sleep(.1)
        else: raise RuntimeError('Warm route was not healthy')
        print('PASS warm tap to live HTTPS and DNS, observed ms',round(1000*(time.monotonic()-start)))
        assert events().count('socks port=') == 1, 'warm start replaced the cached route'
        # No pre-seeded cloud preference. Verify a fresh install after two real connections.
        prefs=adb('shell','run-as',APP,'ls','shared_prefs').split()
        if 'report.xml' in prefs:
            report_prefs=ET.fromstring(adb('shell','run-as',APP,'cat','shared_prefs/report.xml'))
            assert all(e.get('name') not in ('id','bugQueue','pulled','sent') for e in report_prefs)
            assert all(e.get('value')=='false' for e in report_prefs if e.get('name')=='on')
        print('PASS no persisted reporting ID, crash queue or public cloud sync stamp by default')
    finally:
        print('App process running:',bool(adb('shell','pidof',APP,check=False).strip()))
        print('Local TLS fixture alive:',proc.poll() is None)
        for line in events().splitlines():
            if any(k in line for k in ('startup wait=', 'startup hints pool=', 'service command=', 'vpn startup ', 'handoff delta', 'fixture state mode=', 'standby wave=', 'standby prepared count=', 'auto handoff selected=', 'check ok=', 'auto warm', 'alternate mask ', 'scout check=', 'vpn series replies=')):
                print(line.split('err=')[0][:165])
        proc.terminate()
        proc.wait(timeout=10)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as directory:
        run(Path(directory))
