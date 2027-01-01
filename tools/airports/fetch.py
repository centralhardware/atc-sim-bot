"""fetch.py <ICAO> <lat> <lon> [coast]: OpenStreetMap layout (and coastline) into work/osm, plus OurAirports and Natural Earth if missing."""
import json,math,os,subprocess,sys,time
W=os.path.dirname(os.path.abspath(__file__))+'/work'; os.makedirs(W+'/osm',exist_ok=True); os.makedirs(W+'/ne',exist_ok=True)
URLS=['https://overpass-api.de/api/interpreter','https://maps.mail.ru/osm/tools/overpass/api/interpreter']
def curl(out,*a): return subprocess.run(['curl','-sfL','-m','240','-A','atc-sim-data/1.0',*a,'-o',out+'.part']).returncode==0
def q(s,out):
    for i in range(8):
        try:
            assert curl(out,'--data-urlencode','data='+s,URLS[i%2]),'no answer'
            d=json.load(open(out+'.part')); assert d['elements'] and 'error' not in d.get('remark',''),'incomplete'
            os.rename(out+'.part',out); print(out,len(d['elements'])); time.sleep(5); return
        except Exception as e: print('retry',e,flush=True); time.sleep(20)
    sys.exit('FAILED '+out)
def box(dy): dx=dy/math.cos(math.radians(la)); return f'({la-dy},{lo-dx},{la+dy},{lo+dx})'
for f,u in [(f'ourairports_{x}.csv',f'https://davidmegginson.github.io/ourairports-data/{x}.csv') for x in('airports','runways')]+\
  [(f'ne/{a}.json',f'https://raw.githubusercontent.com/nvkelso/natural-earth-vector/master/geojson/ne_10m_{b}.geojson') for a,b in(('coast','coastline'),('lakes','lakes'),('rivers_lake_centerlines','rivers_lake_centerlines'))]:
    if not os.path.exists(f'{W}/{f}'):
        if not curl(f'{W}/{f}',u): sys.exit('FAILED '+u)
        os.rename(f'{W}/{f}.part',f'{W}/{f}')
I,la,lo=sys.argv[1],float(sys.argv[2]),float(sys.argv[3]); b=box(.05)
q(f'[out:json][timeout:200];(way["aeroway"~"^(runway|taxiway|taxilane|parking_position|terminal|apron)$"]{b};node["aeroway"~"^(parking_position|gate)$"]{b};way["building"="terminal"]{b};relation["aeroway"~"^(terminal|apron)$"]{b};);out body geom;',f'{W}/osm/{I}.json')
if 'coast' in sys.argv[4:]: q(f'[out:json][timeout:200];way["natural"="coastline"]{box(.52)};out body geom;',f'{W}/osm/{I}_coast.json')
