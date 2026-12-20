"""Controlled TLS relays on the CI host. Only the exit may contact HTTPS and DoH.
The exit address 127.0.0.1 is reachable from the host entry, never from the Android emulator.
No public proxy credentials and no claim of Russian operator coverage.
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

APP = 'com.vlesscardvpn.preview600'
PROBE = 'com.vlesscardvpn.netprobe'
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
    return adb('logcat','-d','-s','FieldTest:I')


def wait_event(text, seconds):
    end=time.monotonic()+seconds
    while time.monotonic()<end:
        if text in events(): return
        time.sleep(.5)
    raise RuntimeError('No event '+text)


def probe(tag):
    adb('shell','am','force-stop',PROBE)
    adb('shell','am','start','-n',PROBE+'/.ProbeActivity','--es','tag',tag,'--es','urls',
        'https://1.0.0.1/cdn-cgi/trace')
    for _ in range(90):
        result=adb('shell','run-as',PROBE,'cat','files/result.json',check=False)
        if result.startswith('{') and result.rstrip().endswith('}'):
            report=json.loads(result)
            if report.get('tag')==tag:
                assert report.get('vpn') and len(report['results'])==1
                return report['results'][0]
        time.sleep(1)
    raise RuntimeError('Missing independent request: '+tag)


def run(root):
    configs=[]
    links=[]
    for name,port,host in [('entry',8444,'10.0.2.2'),('exit',9444,'127.0.0.1'),('reserve',9444,'127.0.0.2')]:
        key,cert=root/(name+'.key'),root/(name+'.crt')
        subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-days','1',
            '-keyout',str(key),'-out',str(cert),'-subj','/CN=node.test','-addext','subjectAltName=DNS:node.test'],
            capture_output=True,check=True)
        identity=str(uuid.uuid4())
        pin=hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
        links.append(f'vless://{identity}@{host}:{port}?security=tls&sni=node.test&pcs={pin}')
        allowed=['127.0.0.1','127.0.0.2'] if name=='entry' else TESTS+['8.8.8.8','9.9.9.9']
        server={'log':{'loglevel':'warning','access':str(root/(name+'.log'))},
            'inbounds':[{'listen':'127.0.0.2' if name=='reserve' else '127.0.0.1','port':port,'protocol':'vless',
                'settings':{'clients':[{'id':identity,'email':name}],'decryption':'none'},
                'streamSettings':{'network':'tcp','security':'tls',
                    'tlsSettings':{'certificates':[{'certificateFile':str(cert),'keyFile':str(key)}]}}}],
            'outbounds':[{'protocol':'blackhole','tag':'block'},{'protocol':'freedom','tag':'test'}],
            'routing':{'rules':[{'ip':allowed,'network':'tcp','port':9444 if name=='entry' else 443,'outboundTag':'test'}]}}
        # Xray's private-address guard needs one exact loopback exception on
        # the simulated entry server. This config never enters an Android build.
        if name=='entry':
            server['outbounds'][1]['settings']={'finalRules':[
                {'action':'allow','ip':['127.0.0.1/32','127.0.0.2/32'],'network':'tcp','port':'9444'}]}
        config=root/(name+'.json')
        config.write_text(json.dumps(server))
        configs.append(config)

    def start(index):
        return subprocess.Popen(['/tmp/xray/xray','run','-c',str(configs[index])],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    def log(name):
        return (root/(name+'.log')).read_text()
    entry,exit_node=start(0),start(1)
    spare=None
    try:
        adb('install','-g','lite/build/outputs/apk/debug/lite-debug.apk')
        adb('install','-t','vpn-test-probe/build/outputs/apk/debug/vpn-test-probe-debug.apk')
        adb('shell','appops','set',APP,'ACTIVATE_VPN','allow')
        adb('shell','run-as',APP,'mkdir','-p','files','shared_prefs')
        adb('shell','-T','run-as',APP,'sh','-c',"'cat > files/fixture-field.txt'",data='\n'.join(links).encode())
        adb('shell','-T','run-as',APP,'sh','-c',"'cat > shared_prefs/field.xml'",
            data=b'<map><boolean name="tg" value="false" /></map>')
        adb('logcat','-c')
        adb('shell','am','start','-W','-n',APP+'/com.vlesscardvpn.field.FieldActivity')
        wait_event('catalog entries=1 exits=2',50)
        assert entry.poll() is None and exit_node.poll() is None
        start_time=visible('Подключить',tap=True)
        wait_event('live replies=1 success=1',60)
        print('PASS two TLS hops, HTTPS + DNS, ms',round(1000*(time.monotonic()-start_time)),flush=True)
        wait_event('standby=1',40)
        wait_event('rhythm verified=true',55)
        print('PASS generated ingress profile carried two HTTPS + DNS checks on the active pair',flush=True)
        wait_event('live replies=5 success=5',80)
        print('PASS five independent HTTPS and DNS pairs, spare ingress profile verified twice',flush=True)
        Path('connected.png').write_bytes(subprocess.check_output(['adb','exec-out','screencap','-p']))
        request=probe('connected')
        assert request.get('code')==200 and request.get('bytes',0)>0
        assert '127.0.0.1:9444' in log('entry') and 'email: entry' in log('entry')
        assert '1.0.0.1:443' in log('exit') and 'email: exit' in log('exit')
        assert '1.0.0.1:443' not in log('entry')
        print('PASS independent Android UID verified by both authenticated relays',flush=True)
        entry.terminate()
        entry.wait(timeout=10)
        time.sleep(2)
        old=log('exit')
        blocked=probe('blocked')
        assert blocked.get('code')==-1 and not blocked.get('body_bytes_before_error',0)
        assert exit_node.poll() is None and '1.0.0.1:443' not in log('exit')[len(old):]
        print('PASS first hop offline, exit up, no direct transfer or bypass',flush=True)
        wait_event('verifying with TUN retained',70)
        adb('logcat','-c')
        entry=start(0)
        wait_event('original path restored without bridge restart',85)
        assert 'recovering with TUN retained' not in events()
        recovered=probe('recovered')
        assert recovered.get('code')==200 and recovered.get('bytes',0)>0
        print('PASS automatic recovery through both hops without reconnect tap',flush=True)
        # Discard the process and the import fixture. Only the encrypted state may supply the next route.
        adb('shell','run-as',APP,'rm','files/fixture-field.txt')
        adb('shell','am','force-stop',APP)
        adb('logcat','-c')
        adb('shell','am','start','-W','-n',APP+'/com.vlesscardvpn.field.FieldActivity')
        wait_event('catalog entries=1 exits=2',50)
        start_time=visible('Подключить',tap=True)
        wait_event('search remembered=true',25)
        wait_event('live replies=1 success=1',60)
        elapsed=round(1000*(time.monotonic()-start_time))
        wait_event('connected ms=',10)
        print('PASS restarted process with encrypted hints and fresh HTTPS + DNS, tap to live ms',elapsed,flush=True)
        result=probe('warm')
        assert result.get('code')==200 and result.get('bytes',0)>0
        spare=start(2)
        time.sleep(2)
        assert spare.poll() is None
        exit_node.terminate()
        exit_node.wait(timeout=10)
        wait_event('replacement verified twice',95)
        wait_event('handoff using open session',30)
        wait_event('live replies=1 success=1 switches=1',25)
        switched=probe('switched')
        assert switched.get('code')==200 and switched.get('bytes',0)>0
        assert '1.0.0.1:443' in log('reserve') and '127.0.0.2:9444' in log('entry')
        print('PASS verified reserve reused without a second search after exit failure',flush=True)
    finally:
        for proc in (entry,exit_node,spare):
            if proc is None: continue
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=10)
        print(events()[:1300],events()[-1400:])
        crash=adb('logcat','-b','crash','-d','-t','80',check=False)
        if 'FATAL EXCEPTION' in crash:
            print('Crash sites:',[line.split('at ')[-1][:140] for line in crash.splitlines()
                if 'at com.vlesscardvpn.' in line][:6])
        adb('shell','am','force-stop',APP,check=False)


if __name__=='__main__':
    with tempfile.TemporaryDirectory() as d:
        run(Path(d))
