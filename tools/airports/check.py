"""check.py <ICAO>: static and geo checks of nav/<ICAO>.json and work/<ICAO>.rows. ERROR = must fix; WARN = fix or explain in the report."""
import collections,csv,json,math,os,re,sys
H=os.path.dirname(os.path.abspath(__file__)); W=H+'/work'; I=sys.argv[1]; N=json.load(open(f'{H}/nav/{I}.json')); errs=0
def E(*a):
    global errs; errs+=1; print('ERROR',*a)
def Wn(*a): print('WARN ',*a)
def geo(a,b):
    m=math.radians((a[0]+b[0])/2);y=(b[0]-a[0])*(111132.95-559.85*math.cos(2*m)+1.175*math.cos(4*m));x=(b[1]-a[1])*(111412.84*math.cos(m)-93.5*math.cos(3*m))
    return math.hypot(x,y)/1852,math.degrees(math.atan2(x,y))%360
ad=lambda a,b:(b-a+180)%360-180
arp=(N['arp']['lat'],N['arp']['lon']); MV=N['magVar']  # east positive
F={f['name']:(f['lat'],f['lon']) for f in N['fixes']}; ent={f['name'] for f in N['fixes'] if f['entry']}
if len(F)!=len(N['fixes']): E('a fix twice')
def xt(r,p):  # along, cross (right +) NM from the threshold, on the ILS course
    a=(r['lat'],r['lon']); q=(r['locLat'],r['locLon']) if r.get('locLat') else (r['endLat'],r['endLon'])
    c=geo(a,q)[1]; d,b=geo(a,p); t=math.radians(ad(c,b)); return d*math.cos(t),d*math.sin(t)
R={r['id']:r for r in N['runways']}
def recip(i):
    n=(int(i[:2])+17)%36+1; return f'{n:02d}'+{'L':'R','R':'L','C':'C','':''}[i[2:]]
# --- runways against OurAirports and OSM
oa={}
for r in csv.DictReader(open(W+'/ourairports_runways.csv')):
    if r['airport_ident']==I:
        for s in('le','he'):
            if r[s+'_latitude_deg']: oa[r[s+'_ident']]=(float(r[s+'_latitude_deg']),float(r[s+'_longitude_deg']))
osm=[e for e in json.load(open(f'{W}/osm/{I}.json'))['elements'] if e['type']=='way' and e.get('tags',{}).get('aeroway')=='runway']
for i,r in R.items():
    if recip(i) not in R: E(i,'has no reciprocal',recip(i)); continue
    a,b=(r['lat'],r['lon']),(r['endLat'],r['endLon']); L,c=geo(a,b); o=R[recip(i)]
    if r.get('ldaM') and abs(L*1852-r['ldaM'])>60: Wn(i,f"threshold to end {L*1852:.0f} m, published {r['ldaM']} m (displaced threshold?)")
    if abs(ad(c,N['primaryTrack']))>6 and abs(ad(c,N['primaryTrack']+180))>6: Wn(i,f'track {c:.1f} is not along primaryTrack {N["primaryTrack"]}')
    n=int(i[:2])*10
    if abs(ad(n,c-MV))>15: E(i,f'track {c:.1f} true, {c-MV:.1f} mag does not fit the designator')
    if r.get('locLat'):
        d,lc=geo(a,(r['locLat'],r['locLon']))
        if abs(ad(c,lc))>.3: E(i,f'localiser course {lc:.2f} vs runway {c:.2f}')
        if not L-.05<d<L+.7: E(i,f'localiser {d-L:.2f} NM past the runway end')
    if i in oa:
        d=geo(a,oa[i])[0]*1852
        (Wn if d>60 else print)(i,f'threshold {d:.0f} m from OurAirports')
    best=min((min(abs(xt(dict(r,locLat=None),(g['lat'],g['lon']))[1])*1852 for g in (e['geometry'][0],e['geometry'][-1])) for e in osm),default=999)
    if best>25: E(i,f'no OSM runway on this centreline (nearest {best:.0f} m off)')
    if abs(geo((o['endLat'],o['endLon']),a)[0])*1852>800: E(i,"threshold and the reciprocal end differ by more than 800 m")
trk={i:geo((r['lat'],r['lon']),(r['endLat'],r['endLon']))[1] for i,r in R.items()}
against={i for i in R if abs(ad(trk[i],N['primaryTrack']))>90}
explicit=any(R[i]['active'] or R[i].get('departureShare') for i in against); print('other direction:','as given' if explicit else 'mirrored')
for other in(False,True):
    U={i:(R[i] if explicit or not other else R[recip(i)]) for i in R if (i in against)==other}
    arr=[i for i,r in U.items() if r['active']]; dep=[i for i,r in U.items() if (r.get('departureShare') or 0)>0]
    sh=sum((r.get('departureShare') or 0) for r in U.values())
    if abs(sh-1)>.01: E('departure shares sum to',sh)
    use=set(arr)|set(dep); print('direction',other,'arrivals',arr,'departures',dep)
    for i in use:
        c=geo((R[i]['lat'],R[i]['lon']),(R[i]['endLat'],R[i]['endLon']))[1]
        if (abs(ad(c,N['primaryTrack']))>90)!=other: E(i,'on the wrong side of primaryTrack')
    for i in arr:
        if not any(a['runway']==i for a in N['approaches']): E('no approach',i)
    for i in dep:
        if not any(s['runway']==i for s in N['sids']): E('no SID off',i)
    ss=[s for s in N['stars'] if s['runway'] in use]
    if not ss: E('no STARs',other); continue
    for s in ss:
        if s['runway'] not in arr: E(s['name'],'ends at a runway without arrivals',s['runway'])
    for ap in N['airports']:
        b=geo2=None
        p1,p2=math.radians(arp[0]),math.radians(ap['lat']);dl=math.radians(ap['lon']-arp[1])
        b=math.degrees(math.atan2(math.sin(dl)*math.cos(p2),math.cos(p1)*math.sin(p2)-math.sin(p1)*math.cos(p2)*math.cos(dl)))%360
        best=min(abs(ad(b,geo(arp,F[s['entry']])[1])) for s in ss if s['entry'] in F)
        if best>=50: Wn(f"{ap['icao']}: nearest STAR entry {best:.0f} deg off its bearing {b:.0f}")
    def sid_end(s): return geo(arp,F[s['legs'][-1]['fix']])
# --- legs
def legcheck(nm,legs,gs=None,start=None):
    prev=start
    for l in legs:
        f=l['fix']
        if f not in F: E(nm,'unknown fix',f); prev=None; continue
        if prev:
            d,c=geo(prev[1],F[f])
            if d<.3: Wn(nm,f'{prev[0]}-{f} only {d:.2f} NM')
            if l.get('distNm') and abs(d-l['distNm'])>max(.2,.01*l['distNm']): E(nm,f"{prev[0]}-{f} {d:.1f} NM, published {l['distNm']}")
            if l.get('crsMag') is not None and abs(ad(l['crsMag']+MV,c))>(1.5 if d>3 else 3): E(nm,f"{prev[0]}-{f} course {c-MV:.1f} mag, published {l['crsMag']}")
            if prev[2] is not None and abs(ad(prev[2],c))>125: Wn(nm,f'{abs(ad(prev[2],c)):.0f} deg turn at {prev[0]}')
            prev=(f,F[f],c)
        else: prev=(f,F[f],None)
pubd=sum(1 for s in N['stars']+N['sids'] for l in s['legs'][1:] if l.get('distNm') or l.get('crsMag') is not None); tot=sum(len(s['legs'])-1 for s in N['stars']+N['sids'])
print(f'legs with a published course or distance to check against: {pubd}/{tot}')
for s in N['stars']:
    nm=f"STAR {s['name']} {s['runway']}"; legcheck(nm,s['legs'])
    if s['legs'][0]['fix']!=s['entry'] or s['entry'] not in ent: E(nm,'entry')
    d=geo(arp,F[s['entry']])[0]
    if d>=99: E(nm,f'entry {d:.0f} NM out (sector is 100)')
    if d<30: Wn(nm,f'entry only {d:.0f} NM out')
    al=[l['altFt'] for l in s['legs'] if l.get('altFt')]
    if al!=sorted(al,reverse=True): Wn(nm,'levels not descending',al)
    a=next((a for a in N['approaches'] if a['runway']==s['runway']),None); last=s['legs'][-1]['fix']
    if a and last not in a['transitions'] and last not in [l['fix'] for l in a['final']]: E(nm,'ends at',last,'which the approach does not start from')
for s in N['sids']:
    nm=f"SID {s['name']} {s['runway']}"; r=R[s['runway']]; legcheck(nm,s['legs'],start=('DER',(r['endLat'],r['endLon']),geo((r['lat'],r['lon']),(r['endLat'],r['endLon']))[1]))
for a in N['approaches']:
    r=R[a['runway']]; nm=a['name']
    if nm!='ILS '+a['runway']: E('approach name',nm)
    for k,t in a['transitions'].items():
        if t[0]['fix']!=k: E(nm,'transition',k,'starts at',t[0]['fix'])
        legcheck(f'{nm} via {k}',t+a['final'])
    for l in a['final']:
        al,cr=xt(r,F[l['fix']]); gp=r['elevationFt']+50-al*318.4
        if abs(cr)>.15: E(nm,f"{l['fix']} {cr:.2f} NM off the localiser")
        if al>-2: E(nm,l['fix'],'not on final')
        print(f"     {nm} {l['fix']} {-al:.1f} NM out, {l.get('altFt')} ft, glide path {gp:.0f} ft")
        if l.get('altFt') and l['altFt']>gp+100: E(nm,f"{l['fix']} at {l['altFt']} ft is above the glide path ({gp:.0f} ft)")
    if a['missed']['fix'] not in F: E(nm,'missed fix',a['missed']['fix'])
    a1=a['transitions'].keys()
for h in N.get('holds',[]):
    if h['fix'] not in F: E('hold at unknown',h['fix'])
for f,p in F.items():
    if geo(arp,p)[0]>250: E('fix',f,'%.0f NM from the airport'%geo(arp,p)[0])
used={l['fix'] for s in N['stars']+N['sids'] for l in s['legs']}|{l['fix'] for a in N['approaches'] for t in list(a['transitions'].values())+[a['final']] for l in t}|{a['missed']['fix'] for a in N['approaches']}|{h['fix'] for h in N.get('holds',[])}
if set(F)-used: Wn('unused fixes',sorted(set(F)-used))
for f in F:
    if not re.fullmatch(r'[A-Z]{2,5}\d{0,3}',f): E('fix name',f,'cannot be typed or spoken in the sim: 2-5 letters, then up to 3 digits')
for s in N['stars']:
    if not re.fullmatch(r'[A-Z]{2,5} \d[A-Z]',s['name']): E('STAR name',s['name'],'must look like ABBEY 4A')
names=collections.Counter((s['name'],s['runway']) for s in N['stars']); [E('STAR twice',k) for k,v in names.items() if v>1]
# --- traffic
T={t['code'] for t in (N.get('types') or json.load(open(H+'/types.json')))}; AP={a['icao']:a for a in N['airports']}
if not {'A320','A359','B738'}<=T: E('types need A320, A359 and B738')
ref={}
for r in csv.DictReader(open(W+'/ourairports_airports.csv')): ref[r['icao_code'] or r['ident']]=r
if I in AP: E('the airport is its own destination')
for a in N['airlines']:
    for t in a['types']:
        if t not in T: E(a['icao'],'type',t)
    for r in a['routes']:
        if r not in AP: E(a['icao'],'route',r)
    for x in a['numberRanges']:
        if len(x)!=3 or x[0]>x[1]: E(a['icao'],'numberRanges',x)
u={r for a in N['airlines'] for r in a['routes']}
if set(AP)-u: Wn('destinations nobody flies to',sorted(set(AP)-u))
for i,a in AP.items():
    if i not in ref: Wn('destination',i,'not in OurAirports'); continue
    d=geo((a['lat'],a['lon']),(float(ref[i]['latitude_deg']),float(ref[i]['longitude_deg'])))[0]
    if d>2 or ref[i]['iata_code']!=a['iata']: E('destination',i,a['iata'],f"{d:.1f} NM from OurAirports, which has {ref[i]['iata_code']}")
d=geo(arp,(float(ref[I]['latitude_deg']),float(ref[I]['longitude_deg'])))[0]
if d>1.5: E(f'ARP {d:.1f} NM from OurAirports')
# --- ground (as Ground.kt and AirportTest see it)
p=f'{W}/{I}.rows'
if os.path.exists(p):
    t=None;tb=collections.defaultdict(list)
    for l in open(p):
        if l[0]=='#': t=l[2:].strip()
        else: tb[t].append(json.loads(l))
    po={n['node']:(n['lat'],n['lon']) for n in tb['airport_ground_nodes']}; adj=collections.defaultdict(set)
    for e in tb['airport_ground_edges']: adj[e['node_a']].add(e['node_b']);adj[e['node_b']].add(e['node_a'])
    k={next(iter(adj))};q=list(k)
    while q:
        for m in adj[q.pop()]:
            if m not in k:k.add(m);q.append(m)
    if set(po)!=k: E('taxiway graph is not connected')
    st=tb['airport_stands']; print('stands',len(st),collections.Counter(s['terminal'] for s in st))
    if len(st)<40: Wn('only',len(st),'stands')
    terms={s['terminal'] for s in st}; at=tb['airports'][0]['airline_terminals']
    for a,g in at.items():
        if g not in terms: E('airline_terminals',a,'->',g,'has no stands')
    ex=[n['node'] for n in tb['airport_ground_nodes'] if n['exit_order']>0]
    for i,r in R.items():
        inuse=r['active'] or R[recip(i)]['active'] or r.get('departureShare') or R[recip(i)].get('departureShare')
        if not inuse: continue
        L=geo((r['lat'],r['lon']),(r['endLat'],r['endLon']))[0]; c=geo((r['lat'],r['lon']),(r['endLat'],r['endLon']))[1]; got=[]
        for n in ex:
            al,cr=xt(r,po[n])
            if abs(cr)<.03 and 0<=al<=L:
                ang=min([abs(ad(c,geo(po[n],po[m])[1])) for m in adj[n]] or [180]); got.append((round(al,2),round(ang)))
        got.sort(); print('     exits',i,'NM/angle',got)
        if not got: E(i,'has no exits')
        elif len(got)<=2: Wn(i,'only',len(got),'exits: fine if the AIP says so')
        if (r['active'] or R[recip(i)]['active']) and not any(.75<=a<=1.75 and g<=100 for a,g in got): Wn(i,'no forward exit 0.75-1.75 NM down: a landing may block the runway too long')
    if not any(s['kind']=='coastline' for s in tb['airport_shapes']): E('no coastline')
else: print('no rows file yet: run build.py')
print('ERRORS',errs); sys.exit(errs>0)
