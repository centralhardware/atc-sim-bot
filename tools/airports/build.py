"""build.py <ICAO> <revision>: nav/<ICAO>.json + work/osm (+ coast) -> work/<ICAO>.rows. See README.md."""
import collections,json,math,os,re,sys,time
H=os.path.dirname(os.path.abspath(__file__)); W=H+'/work'; I=sys.argv[1]; REV=int(sys.argv[2])
N=json.load(open(f'{H}/nav/{I}.json')); G=N['ground']
la0,lo0=N['arp']['lat'],N['arp']['lon']; C=math.cos(math.radians(la0))
V=lambda p:((p[1]-lo0)*60*C,(p[0]-la0)*60)
D=lambda a,b:math.dist(V(a),V(b))
rr=lambda g:[round(g['lat'],6),round(g['lon'],6)]
els=json.load(open(f'{W}/osm/{I}.json'))['elements']
T=lambda e:e.get('tags',{})
# ---- ground
pos={};
for e in els:
    if e['type']=='way':
        for n,g in zip(e['nodes'],e['geometry']): pos[str(n)]=rr(g)
adj=collections.defaultdict(set);edges=[]
kinds=('taxiway','taxilane')
skipw=set(G.get('skipWays',[]))
for e in els:
    if e['type']=='way' and T(e).get('aeroway') in kinds and e['id'] not in skipw:
        for a,b in zip(map(str,e['nodes']),map(str,e['nodes'][1:])):
            if a!=b: edges.append([a,b,T(e).get('ref','')]); adj[a].add(b);adj[b].add(a)
ids=[r['id'] for r in N['runways']]
def isrw(e):
    ref=set(re.split(r'[/;]',T(e).get('ref','')))
    ref={G.get('runwayRefs',{}).get(x,x) for x in ref}
    return e['type']=='way' and T(e).get('aeroway')=='runway' and ref&set(ids) and e['id'] not in skipw
rws=[e for e in els if isrw(e)]; rn={str(n) for e in rws for n in e['nodes']}
seen=set();comps=[]
for s in list(adj):
    if s in seen: continue
    q=[s];k={s}
    while q:
        for m in adj[q.pop()]:
            if m not in k:k.add(m);q.append(m)
    seen|=k;comps.append(k)
comps.sort(key=len,reverse=True); print('taxiway components',[len(k) for k in comps][:8])
main=comps[0]; edges=[e for e in edges if e[0] in main]; exits=sorted(rn&main)
outl=[]
for e in els:
    if T(e).get('aeroway')=='terminal' or T(e).get('building')=='terminal':
        gs=[e['geometry']] if e['type']=='way' else [m['geometry'] for m in e['members'] if m.get('role')=='outer' and 'geometry' in m]
        name=T(e).get('name:en') or T(e).get('name','')
        if re.search(G.get('skipTerminals','$^'),name): continue
        grp=next((g for rx,g in G.get('terminalGroups',[]) if re.search(rx,name)),G['airlineTerminals']['_default'])
        for g in gs: outl.append(dict(name=name,group=grp,outline=[rr(p) for p in g]))
assert outl,'no terminal outlines'
near=lambda p:min(D(p,q) for o in outl for q in o['outline'])
free=list(main-rn); stands={};skip=[]
pat=re.compile(G.get('standPattern',r'^[A-Z]?\d{1,3}[A-Z]?$'))
def group(ref,p):
    for rx,g in G.get('standGroups',[]):
        if re.search(rx,ref): return g
    if G.get('standGroupByTerminal'): return min(outl,key=lambda o:min(D(p,q) for q in o['outline']))['group']
    return G['airlineTerminals']['_default']
for e in els:
    ref=T(e).get('ref','').strip()
    if T(e).get('aeroway')!='parking_position' or not pat.match(ref): continue
    if e['type']=='way':
        a,b=str(e['nodes'][0]),str(e['nodes'][-1])
        if near(pos[a])<near(pos[b]): a,b=b,a
        pa,pb=pos[a],pos[b]; node=a if a in main and a not in rn else None
    else: pa=pb=rr(e); node=None
    if G.get('maxTerminalNm') and near(pb)>G['maxTerminalNm']: continue
    node=node or min(free,key=lambda n:D(pos[n],pa))
    if D(pos[node],pa)>(.06 if e['type']=='way' else .09): skip.append(ref);continue
    stands.setdefault(ref,dict(ref=ref,lat=pb[0],lon=pb[1],terminal=group(ref,pb),node=node))
for x in G.get('extraStands',[]):  # published stand coordinates where OSM has none
    p=[x['lat'],x['lon']]; node=min(free,key=lambda n:D(pos[n],p))
    if D(pos[node],p)>.12: skip.append(x['ref']);continue
    stands.setdefault(x['ref'],dict(ref=x['ref'],lat=p[0],lon=p[1],terminal=x.get('terminal') or group(x['ref'],p),node=node))
stands=[stands[k] for k in sorted(stands,key=lambda r:(re.sub(r'\d.*','',r),int(re.search(r'\d+',r)[0]) if re.search(r'\d',r) else 0,r))]
print('stands',dict(collections.Counter(s['terminal'] for s in stands)),'skipped (too far from a taxiway)',skip)
aprons=[[rr(p) for p in e['geometry']] for e in els if T(e).get('aeroway')=='apron' and e['type']=='way']
# ---- coastline (or rivers and lakes inland)
def simp(p,e):
    keep={0,len(p)-1};st=[(0,len(p)-1)]
    while st:
        i,j=st.pop();a,b=p[i],p[j];n=math.dist(a,b);best,k=0,0
        for m in range(i+1,j):
            q=abs((b[0]-a[0])*(a[1]-p[m][1])-(a[0]-p[m][0])*(b[1]-a[1]))/n if n else math.dist(p[m],a)
            if q>best:best,k=q,m
        if best>e: keep.add(k);st+=[(i,k),(k,j)]
    return [p[i] for i in sorted(keep)]
def clip(line,keep):
    out=[];run=[]
    for p in line+[None]:
        if p is not None and keep(p): run.append(p)
        else:
            if len(run)>1: out.append(run)
            run=[]
    return out
inside=lambda p:max(abs(p[0]),abs(p[1]))<=30
res=[];cf=f'{W}/osm/{I}_coast.json'
if os.path.exists(cf):
    ways=[(e['nodes'],[V(rr(g)) for g in e['geometry']]) for e in json.load(open(cf))['elements']]
    start={w[0][0]:i for i,w in enumerate(ways)};ends={w[0][-1] for w in ways};used=set()
    for i in sorted(range(len(ways)),key=lambda i:ways[i][0][0] in ends):
        if i in used: continue
        pts=[];j=i
        while j is not None and j not in used:
            used.add(j);n,p=ways[j];pts+=p if not pts else p[1:];j=start.get(n[-1])
        size=max(max(p[k] for p in pts)-min(p[k] for p in pts) for k in(0,1))
        if pts[0]==pts[-1] and size<.3: continue
        for r in clip(pts,inside):
            s=simp(r,.02 if min(math.hypot(*p) for p in r)<12 else .06)
            if len(s)>1: res.append(s)
src=[('coast',lambda p:math.hypot(*p)<=150 and not(os.path.exists(cf) and inside(p)))]
if N.get('inlandWater') or not os.path.exists(cf): src+=[('rivers_lake_centerlines',lambda p:math.hypot(*p)<=150),('lakes',lambda p:math.hypot(*p)<=150)]
for f,keep in src:
    for ft in json.load(open(f'{W}/ne/{f}.json'))['features']:
        g=ft['geometry']
        if not g: continue
        c=g['coordinates']; ls={'LineString':lambda:[c],'MultiLineString':lambda:c,'Polygon':lambda:c,'MultiPolygon':lambda:[r for p in c for r in p]}[g['type']]()
        for l in ls:
            if not any(abs(q[1]-la0)<2.6 and abs(q[0]-lo0)<2.6/C for q in l): continue
            for r in clip([V((q[1],q[0])) for q in l],keep): res.append(simp(r,.3 if f=='coast' else .1))
coast=[[[round(x,3),round(y,3)] for x,y in l] for l in res]; print('coastline lines',len(coast),'points',sum(map(len,coast)))
# ---- rows
K={n for e in edges for n in e[:2]}; eo={n:i+1 for i,n in enumerate(exits)}
def legs(l): return [dict(fix=x['fix'],alt_ft=x.get('altFt') or 0,speed_kt=x.get('speedKt') or 0) for x in l]
none=dict(missed_alt_ft=0,missed_fix='',missed_hold_inbound=0,missed_hold_turn='')
pr=[dict(kind='star',name=s['name'],runway=s['runway'],entry=s['entry'],legs=legs(s['legs']),transitions={},**none) for s in N['stars']]
pr+=[dict(kind='sid',name=s['name'],runway=s['runway'],entry='',legs=legs(s['legs']),transitions={},**none) for s in N['sids']]
pr+=[dict(kind='approach',name=a['name'],runway=a['runway'],entry='',legs=legs(a['final']),transitions={k:legs(v) for k,v in a['transitions'].items()},
     missed_alt_ft=a['missed']['altFt'],missed_fix=a['missed']['fix'],missed_hold_inbound=a['missed']['holdInbound'],missed_hold_turn=a['missed'].get('holdTurn','R')) for a in N['approaches']]
def shape(k,n,g,p): return dict(kind=k,name=n,group_name=g,points=p)
tabs=collections.OrderedDict()
tabs['airport_runways']=[dict(id=r['id'],lat=r['lat'],lon=r['lon'],elevation_ft=r['elevationFt'],end_lat=r['endLat'],end_lon=r['endLon'],active=r['active'],loc_lat=r.get('locLat') or 0,loc_lon=r.get('locLon') or 0,departure_share=r.get('departureShare') or 0) for r in N['runways']]
tabs['airport_fixes']=[dict(name=f['name'],lat=f['lat'],lon=f['lon'],entry=f['entry'],approximate=f.get('approximate',False)) for f in N['fixes']]
types=N.get('types') or json.load(open(f'{H}/types.json'))
tabs['airport_aircraft_types']=types
tabs['airport_airlines']=[dict(airline=a['icao'],telephony=a['telephony'],types=a['types'],weight=a['weight'],routes=a['routes'],number_ranges=a['numberRanges'],suffix_share=a.get('suffixShare',0)) for a in N['airlines']]
tabs['airport_destinations']=[dict(destination=a['icao'],iata=a['iata'],city=a['city'],lat=a['lat'],lon=a['lon']) for a in N['airports']]
tabs['airport_procedures']=pr
tabs['airport_holds']=[dict(fix=h['fix'],inbound=h['inbound'],turn=h.get('turn','R'),minutes=h.get('minutes',1),min_alt_ft=h.get('minAltFt') or 0,max_alt_ft=h.get('maxAltFt') or 0,max_kt=h.get('maxKt') or 0) for h in N.get('holds',[])]
tabs['airport_ground_nodes']=[dict(node=n,lat=pos[n][0],lon=pos[n][1],exit_order=eo.get(n,0)) for n in sorted(K)]
tabs['airport_ground_edges']=[dict(node_a=a,node_b=b,taxiway=t) for a,b,t in edges]
tabs['airport_stands']=[dict(s,ref_inferred=False) for s in stands]
tabs['airport_shapes']=[shape('runway','/'.join(G.get('runwayRefs',{}).get(x,x) for x in T(e).get('ref','').split('/')),'',[rr(p) for p in e['geometry']]) for e in rws]+[shape('terminal',o['name'],o['group'],o['outline']) for o in outl]+\
  [shape('apron','','',a) for a in aprons]+[shape('closed_runway',r['ref'],'',r['line']) for r in N.get('closedRunways',[])]+[shape('coastline','','',l) for l in coast]
notes={k:v for k,v in N['notes'].items()}
notes['ground_source']='OpenStreetMap contributors, via Overpass API, fetched '+time.strftime('%Y-%m-%d',time.localtime(os.path.getmtime(f'{W}/osm/{I}.json')))+'. Data (c) OpenStreetMap contributors, available under the Open Database License (ODbL) 1.0: https://www.openstreetmap.org/copyright. '+G.get('note','')
notes['coastline_source']=('Within 30 NM of the ARP: OpenStreetMap coastline, (c) OpenStreetMap contributors, ODbL 1.0 (https://www.openstreetmap.org/copyright), simplified 0.02-0.06 NM, islands under 0.3 NM left out. Beyond, to 150 NM: Natural Earth 10m (public domain), simplified 0.3 NM. ' if os.path.exists(cf) else 'Natural Earth 10m coastline, rivers and lakes (public domain) within 150 NM, simplified 0.1-0.3 NM. ')+'NM east/north of the ARP.'
tabs['airports']=[dict(iata=N['iata'],city=N['city'],approach_call=N['approachCall'],departure_call=N['departureCall'],tower_call=N['towerCall'],tower_freqs=N['towerFreqs'],primary_track=N['primaryTrack'],credit=N['credit'],lat=la0,lon=lo0,
  ground_attribution='Ground layout (c) OpenStreetMap contributors, ODbL',airline_terminals=G['airlineTerminals'],notes=notes)]
with open(f'{W}/{I}.rows','w') as f:
    for t,rows in tabs.items():
        f.write(f'# {t}\n')
        for i,r in enumerate(rows):
            h=dict(icao=I,revision=REV)
            if t!='airports': h['seq']=i
            f.write(json.dumps({**h,**r},separators=(',',':'),ensure_ascii=False)+'\n')
print('nodes',len(K),'edges',len(edges),'exits',len(exits),'stands',len(stands),'->',f'work/{I}.rows',os.path.getsize(f'{W}/{I}.rows'))
