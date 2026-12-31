"""Tests the photo engine on hard, simulated phone shots. Run: python3 engine-test/test_engine.py lib.so outdir"""
import ctypes as C, sys, time, os, numpy as np, cv2
from skimage import data
L=C.CDLL(sys.argv[1]); OUT=sys.argv[2]; os.makedirs(OUT,exist_ok=True)
L.eng_new.restype=C.c_void_p
P=C.c_void_p
for n,a in dict(eng_free=[P],eng_rgba=[P,P,C.c_int],eng_merge=[P,P],eng_plain=[P,P,C.c_int,C.c_int,C.c_int],eng_render=[P,P,P,C.c_int,C.c_int,C.c_int]).items(): getattr(L,n).argtypes=a
KEYS="night hdr clarity clean colour warmth contrast fade mono crystal".split()
def run(frames,rot=0,mir=0,**s):
    h,w=frames[0].shape[:2]; e=L.eng_new(w,h)
    for f in frames:
        a=np.ascontiguousarray(cv2.cvtColor(f,cv2.COLOR_BGR2RGBA)); L.eng_rgba(e,a.ctypes.data,w*4)
    r=np.zeros(7,np.float32); t=time.time(); L.eng_merge(e,r.ctypes.data); t1=time.time()-t
    w&=~1;h&=~1
    d=dict(night=0,hdr=.5,clarity=.6,clean=.6,colour=.5,warmth=0,contrast=0,fade=0,mono=0,crystal=0); d.update(s)
    S=np.array([d[k] for k in KEYS],np.float32); ow,oh=(h,w) if rot in(90,270) else (w,h)
    o=np.zeros((oh,ow,4),np.uint8); t=time.time(); L.eng_render(e,S.ctypes.data,o.ctypes.data,ow*4,rot,mir); t2=time.time()-t
    p=np.zeros((oh,ow,4),np.uint8); L.eng_plain(e,p.ctypes.data,ow*4,rot,mir); L.eng_free(e)
    b=lambda x:cv2.cvtColor(x,cv2.COLOR_RGBA2BGR)
    return b(o),b(p),dict(zip("frames ref used noise residual agree sharp".split(),r.round(2).tolist()),merge_s=round(t1,2),render_s=round(t2,2))
def scene(src,n=8,light=.35,phot=160,shake=8,blur=(),mover=False,seed=1):
    rng=np.random.default_rng(seed); lin=(src/255.)**2.2; h,w=lin.shape[:2]; fr=[]; clean=[]
    for i in range(n):
        s=lin.copy()
        if mover:
            x=int(w*.3+i*w*.03); cv2.circle(s,(x,int(h*.5)),h//9,(.1,.55,.9),-1); cv2.circle(s,(x-10,int(h*.5)-10),h//30,(.9,.9,.9),-1)
        M=cv2.getRotationMatrix2D((w/2,h/2),rng.normal(0,.3)if i else 0,1); M[:,2]+=rng.normal(0,shake,2) if i else 0
        im=cv2.warpAffine(s,M,(w,h),flags=cv2.INTER_CUBIC,borderMode=cv2.BORDER_REFLECT).clip(0,1)
        im=cv2.GaussianBlur(im,(0,0),.8)*light
        if i in blur:
            k=np.zeros((15,15),np.float32); cv2.line(k,(1,3),(13,11),1,1); im=cv2.filter2D(im,-1,k/k.sum())
        clean.append((im.clip(0,1)**(1/2.2)*255).astype(np.float32))
        im=rng.poisson(im.clip(0,1)*phot)/phot+rng.normal(0,.006,im.shape)
        fr.append((im.clip(0,1)**(1/2.2)*255).astype(np.uint8))
    return fr,clean
up=lambda a,f:cv2.resize(cv2.cvtColor(a,cv2.COLOR_RGB2BGR),None,fx=f,fy=f,interpolation=cv2.INTER_CUBIC)
coffee,moto,cat=up(data.coffee(),2),up(cv2.imread(os.path.join(os.path.dirname(data.__file__),'motorcycle_left.png'))[...,::-1].copy(),1.6),up(data.chelsea(),2.6)
NEUTRAL=dict(hdr=0,clarity=0,colour=.32)
def check(ok,msg): print(('PASSED: ' if ok else 'FAILED: ')+msg); check.bad+=not ok
check.bad=0
def grain(a): g=a[...,1].astype(np.float32); return np.median(np.abs(g-cv2.GaussianBlur(g,(0,0),2)))
def save(n,a,b): cv2.imwrite(f'{OUT}/{n}.png',np.vstack([a[:b.shape[0],:b.shape[1]],b]))
f,_=scene(coffee,blur=(0,3)); o,p,r=run(f); print('dim+blurred',r); save('dim',f[0],o)
check(r['ref'] not in(0,3) and r['used']==6,'leaves out shaken frames'); check(grain(o)<grain(f[1])*.8,f'less grain even after brightening {grain(f[1]):.1f}->{grain(o):.1f}')
f,c=scene(moto,light=.8,phot=400,shake=12); o,p,r=run(f); print('detail',r); save('detail',f[0],o); check(r['agree']>.6,'lines up a detailed scene with big shake')
f,c=scene(moto,light=.8,phot=250,mover=True); o,p,r=run(f); print('moving',r); save('moving',f[int(r['ref'])],o)
f,c=scene(cat,light=.12,phot=220,n=10); o,p,r=run(f,night=1,hdr=.8); print('night',r); save('night',f[0],o); check(o.mean()>f[0].mean()*1.4,'night photo is much brighter')
f,c=scene(cat,light=.9,phot=900,shake=2,n=1); o,p,r=run(f); print('single',r); save('single',f[0],o)
f,c=scene(moto,light=.8,phot=2000,n=4); o1,_,_=run(f); o2,_,_=run(f,rot=90); o3,_,_=run(f,rot=270,mir=1)
check(np.array_equal(cv2.rotate(o1,cv2.ROTATE_90_CLOCKWISE),o2) and np.array_equal(cv2.rotate(o1,cv2.ROTATE_90_COUNTERCLOCKWISE)[:,::-1],o3),'turns and mirrors correctly')
for nm,v in dict(flat=128,black=0,white=255).items():
    o,_,r=run([np.full((300,401,3),v,np.uint8)]*3); check(o.std()<2,f'{nm} picture stays clean')
o,_,r=run([np.random.randint(0,255,(66,34,3),np.uint8) for _ in range(3)]); check(True,'tiny noisy picture does not crash')
if len(sys.argv)>3:
    big=cv2.resize(moto,(4608,3456)); f,_=scene(big,n=2,light=.6); f=[f[i%2] for i in range(8)]; o,p,r=run(f); print('16MP x8',r)
sys.exit(check.bad)
