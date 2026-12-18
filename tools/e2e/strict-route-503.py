"""One-device integration check. Local authenticated VLESS/TLS, separate Android UID.
The server only forwards HTTPS to public test and DoH addresses. No personal URLs or keys.
"""
import json
import hashlib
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
    config = root/'host.json'
    config.write_text(json.dumps(server))
    proc = subprocess.Popen(['/tmp/xray/xray','run','-c',str(config)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    try:
        pin = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
        state = {'servers':[{'name':'fixture','protocol':'vless','security':'tls','sni':'node.test',
                            'address':'10.0.2.2','port':8444,'secret':identity,'pcs':pin,'source':'manual'}],
                 'states':{}, 'e2e_select':['fixture'], 'settings':{
                     'rev':85, 'mode':'SERVERS','tunnelOnly':True,'ruWhitelist':True,'ruAllDirect':True,
                     'autoUpdateSubs':False,'autoOptimize':False,'autoHeal':False,'autoChainSearch':False,
                     'subscriptions':[],'lastSubRefresh':4102444800000,'welcomeSound':False,
                     'testUrl':'https://1.1.1.1/cdn-cgi/trace'}}
        adb('install','-g','app/build/outputs/apk/debug/app-debug.apk')
        adb('install','-t','vpn-test-probe/build/outputs/apk/debug/vpn-test-probe-debug.apk')
        assert proc.poll() is None, 'fixture failed to start'
        adb('shell','appops','set',APP,'ACTIVATE_VPN','allow')
        adb('shell','run-as',APP,'mkdir','-p','files','shared_prefs')
        adb('shell','-T','run-as',APP,'sh','-c',"'cat > shared_prefs/report.xml'", data=b'<map><boolean name="on" value="false" /></map>')
        adb('shell','-T','run-as',APP,'sh','-c',"'cat > files/state.json'",data=json.dumps(state).encode())
        assert 'fixture' in adb('shell','run-as',APP,'cat','files/state.json')
        adb('logcat','-c')
        adb('shell','am','start','-W','-n',APP+'/.MainActivity','--ez','e2e_reload','true','--ez','e2e_connect','true')
        for _ in range(45):
            logs = adb('logcat','-d','-s','E2E:I')
            assert 'connect failed' not in logs, 'VPN connection failed'
            if 'socks port=' in logs and 'auth=true' in logs:
                break
            time.sleep(1)
        else:
            raise RuntimeError('No authenticated local VPN listener')
        print('PASS authenticated local listener')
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
    finally:
        proc.terminate()
        proc.wait(timeout=10)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as directory:
        run(Path(directory))
