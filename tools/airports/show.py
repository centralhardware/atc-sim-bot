"""show.py <ICAO>: prints nav/<ICAO>.json for review."""
import json,os,sys
n=json.load(open(f"{os.path.dirname(os.path.abspath(__file__))}/nav/{sys.argv[1]}.json"))
for k,v in n['notes'].items(): print(k,':',v)
print({k:n.get(k) for k in('primaryTrack','magVar','arp','towerFreqs','approachCall','departureCall','towerCall','city','iata','credit','closedRunways','holds')})
for r in n['runways']: print(r)
f=lambda ls:' '.join(f"{l['fix']}:{l.get('altFt') or ''}/{l.get('speedKt') or ''}" for l in ls)
for s in n['stars']+n['sids']: print(s['name'],s['runway'],f(s['legs']))
for a in n['approaches']: print(a['name'],{k:f(t) for k,t in a['transitions'].items()},'|',f(a['final']),'|',a['missed'])
print([(a['icao'],a['telephony'],a['weight']) for a in n['airlines']]); print('approx',[f['name'] for f in n['fixes'] if f.get('approximate')])
print({k:v for k,v in n['ground'].items() if k!='extraStands'})
