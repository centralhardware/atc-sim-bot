"""integrate.py <version> <ICAO> <Name>: adds the airport's rows file and its migration class to the repo."""
import os,shutil,sys
v,i,n=sys.argv[1:]; H=os.path.dirname(os.path.abspath(__file__)); R=H+'/../../server/src/main/'
shutil.copyfile(f'{H}/work/{i}.rows',f'{R}resources/db/clickhouse/data/V{v}__{i}.rows')
f=R+'kotlin/atc/AirportTables.kt'; s=open(f).read(); c=f'V{v}__{n.replace(" ","_")}'
if c not in s:
    a='/** The scenarios: id → JSON,'; assert s.count(a)==1
    s=s.replace(a,f'/** {n} ({i}). */\n@Suppress("ClassName")\nclass {c} : RowsMigration("V{v}__{i}.rows")\n\n'+a)
    l=next(x for x in s.split('\n') if x.startswith('val DATA_MIGRATIONS')); s=s.replace(l,l[:-1]+f', {c}())')
open(f,'w').write(s)
