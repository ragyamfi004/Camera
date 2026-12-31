"""Uses Aniwa on a virtual phone the way a person would. Saves screenshots and the photos it makes."""
import pathlib, re, subprocess, sys, time, xml.etree.ElementTree as ET
PKG='com.aniwa.camera'; OUT=pathlib.Path('phone-test'); OUT.mkdir(exist_ok=True); bad=[]
def adb(*a,ok=True):
    r=subprocess.run(['adb',*a],capture_output=True,text=True,timeout=120,errors='replace')
    if ok and r.returncode: print('adb',a,r.stdout,r.stderr)
    return r.stdout
sh=lambda c:adb('shell',c)
def check(ok,m):
    print(('PASSED: ' if ok else 'FAILED: ')+m,flush=True)
    if not ok: bad.append(m)
def nodes():
    for _ in range(4):
        sh('uiautomator dump /sdcard/u.xml'); x=adb('exec-out','cat','/sdcard/u.xml')
        try: return list(ET.fromstring(x[x.index('<?xml'):]).iter('node'))
        except Exception: time.sleep(1)
    return []
def find(t):
    for n in nodes():
        if t in (n.get('content-desc'),n.get('text')):
            a=list(map(int,re.findall(r'\d+',n.get('bounds')))); return (a[0]+a[2])//2,(a[1]+a[3])//2
def tap(t,wait=1.5):
    p=find(t)
    if not p: check(False,f'"{t}" is on screen'); shot('missing-'+re.sub(r'\W','',t)); return False
    sh(f'input tap {p[0]} {p[1]}'); time.sleep(wait); return True
def shot(n):
    with open(OUT/f'{n}.png','wb') as f: subprocess.run(['adb','exec-out','screencap','-p'],stdout=f,timeout=60)
def files(ext='jpg'): return set(x for x in sh('ls /sdcard/DCIM/Aniwa 2>/dev/null').split() if x.endswith(ext))
def photo(name,secs=90):
    before=files(); t=time.time(); again=False
    if not tap('Take photo',1): return
    if name=='photo': shot('taking')
    while time.time()-t<secs and not files()-before:
        time.sleep(1)
        if time.time()-t>35 and not again: # the virtual camera itself sometimes dies; Aniwa asks for the photo again
            again=True; print('NOTE: second press for',name); tap('Take photo',1)
    new=files()-before; check(len(new)==1,f'{name}: one photo saved ({time.time()-t:.0f}s on the slow virtual phone)')
    time.sleep(3)
    for f in new: adb('pull',f'/sdcard/DCIM/Aniwa/{f}',str(OUT/f'saved-{name}.jpg'))
alive=lambda:bool(sh(f'pidof {PKG}').strip())
adb('install','-r','-g',str(next(pathlib.Path('apk').rglob('*x86_64*.apk')))); adb('logcat','-c')
sh('settings put system screen_off_timeout 1800000'); sh(f'am start -W -n {PKG}/.MainActivity'); time.sleep(8); shot('home'); check(alive(),'app opens')
photo('photo'); shot('after-photo')
if tap('Last photo',2.5): shot('compare'); check(find('Before and after') is not None,'before/after opens'); tap('Back to camera')
if tap('Vivid'): photo('vivid')
tap('Clear')
if tap('Night mode',3): shot('night'); photo('night',150)
if tap('Portrait mode',3): shot('portrait'); tap('Stage'); photo('portrait',150); tap('Studio'); shot('portrait-after')
if tap('Pro mode',3): shot('pro'); photo('pro')
if tap('Photo mode',3): tap('Zoom 2'); photo('zoom'); tap('Zoom 1')
if tap('Switch camera',5): shot('selfie'); photo('selfie'); tap('Switch camera',5)
if tap('Video mode',4):
    shot('video'); p=find('Record video'); tap('Record video',6); shot('recording'); sh(f'input tap {p[0]} {p[1]}'); time.sleep(5); check(len(files('mp4'))==1,'video saved')
    for f in files('mp4'): adb('pull','/sdcard/DCIM/Aniwa/'+f,str(OUT/'saved-video.mp4'))
tap('Photo mode',3)
if tap('Settings',2):
    shot('settings')
    if tap('Camera checker',2): shot('checker'); t=[n.get('text') for n in nodes() if 'Last photo' in (n.get('text') or '')]; print('REPORT',*(t or ['?'])); (OUT/'report.txt').write_text('\n'.join(t))
    tap('Back to camera')
for name,mode in (('dim-coffee','Photo mode'),('person','Portrait mode')):
    tap(mode,3); f=f'{name}.jpg'; sh('rm -f /sdcard/Download/*.jpg')
    adb('push',f'ci/samples/{f}',f'/sdcard/Download/{f}'); sh(f'am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/{f}'); time.sleep(3)
    b=files()
    if not tap('Rescue an old photo',5): continue
    shot('picker-'+name)
    if not find('Downloads'): tap('Show roots',2); tap('Downloads',4)
    shot('picker2-'+name)
    p=[list(map(int,re.findall(r'\d+',n.get('bounds')))) for n in nodes() if 'thumb' in (n.get('resource-id') or '')]
    p=[q for q in p if q[2]-q[0]>40]
    if not p: check(False,'picker shows the sample'); sh('input keyevent 4'); sh('input keyevent 4'); continue
    sh(f'input tap {(p[-1][0]+p[-1][2])//2} {(p[-1][1]*1+p[-1][3]*2)//3}'); time.sleep(1)
    t=time.time()
    while time.time()-t<150 and not files()-b: time.sleep(1)
    check(len(files()-b)==1,f'rescue {name}: improved and saved'); time.sleep(4); shot('rescue-'+name)
    check(find('Before and after') is not None,f'rescue {name}: shows before and after')
    q=find('Before and after')
    if q:
        for _ in range(2): sh(f'input tap {q[0]} {q[1]} & input tap {q[0]} {q[1]}'); time.sleep(.2)
        time.sleep(3); shot('zoomed-'+name)
    b2=files()
    if tap('Before + after',1):
        t=time.time()
        while time.time()-t<150 and not files()-b2: time.sleep(1)
        time.sleep(5); check(len(files()-b2)==1,f'{name}: 4K before and after saved'); shot('share-'+name)
        for n in files()-b2: adb('pull','/sdcard/DCIM/Aniwa/'+n,str(OUT/f'pair-{name}.jpg'))
        sh('input keyevent 4'); time.sleep(1)
    for n in [n for n in files()-b if 'PAIR' not in n]: adb('pull','/sdcard/DCIM/Aniwa/'+n,str(OUT/f'rescue-{name}.jpg'))
    tap('Back to camera',2)
tap('Photo mode',3)
sh('input keyevent 3'); time.sleep(2); sh(f'am start -n {PKG}/.MainActivity'); time.sleep(5); photo('reopen')
for _ in range(3): sh('input keyevent 3'); time.sleep(.6); sh(f'am start -n {PKG}/.MainActivity'); time.sleep(.6)
time.sleep(5); check(alive(),'survives quick leaving and coming back')
c=adb('logcat','-d','-b','crash'); check(PKG not in c,'no crashes'); print(c[-4000:] if PKG in c else '')
print('MEMORY',[l.strip() for l in sh(f'dumpsys meminfo {PKG}').splitlines() if 'TOTAL' in l][:1])
(OUT/'log.txt').write_text(adb('logcat','-d')[-400000:])
for f in OUT.glob('*.jpg'):
    d=f.read_bytes(); i=2
    while d[i+1] not in (0xC0,0xC2): i+=2+int.from_bytes(d[i+2:i+4],'big')
    h,w=(int.from_bytes(d[i+5+k:i+7+k],'big') for k in (0,2)); print('SIZE',f.name,w,'x',h); check(max(w,h)>=(2560 if 'saved' in f.name else 3839),f'{f.name} is enlarged as far as it should be')  # the fake camera is only 640x480
print('RESULT',len(bad),'problems',bad); sys.exit(1 if bad else 0)
