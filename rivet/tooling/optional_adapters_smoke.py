"""Live pinned-mod adapter regression in isolated profiles and an explicit test PostgreSQL."""
import argparse,os,sys,secrets,subprocess,time,shutil,json,uuid,hashlib,platform,re
from adapter_fixtures import verify as verify_fixtures, install as install_fixtures
from ci_runtime import build_or_restore
from pathlib import Path
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('work',type=Path)
parser.add_argument('--mods',required=True,type=Path,help='Seven integration mods plus Create and Balm; copied only into the test profiles')
parser.add_argument('--database-port',type=int,default=55453)
parser.add_argument('--database',help='Existing isolated test database; uses RIVET_TEST_DB_PASSWORD and does not start Docker')
parser.add_argument('--game-port',type=int,default=25592)
parser.add_argument('--scenario',action='append',choices=['core','access','waystones','access-server'])
args=parser.parse_args()
root=Path(__file__).resolve().parents[2];sys.path.insert(0,str(root/'rivet/tooling'))
from map_network import prepare,command,verify,stop
manifest=verify_fixtures(args.mods)
properties=(root/'gradle.properties').read_text()
if not re.search(r'^neoVersion='+re.escape(manifest['neoforge'])+r'$',properties,re.M):raise ValueError('Pinned adapters require the declared NeoForge version')
if args.database and (not re.fullmatch(r'rivet_[a-z0-9_]+',args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD')):raise ValueError('External database must be an isolated rivet_* database with RIVET_TEST_DB_PASSWORD')
work=args.work.resolve();work.mkdir(parents=True,exist_ok=True)
if (work/'server/world').exists():raise ValueError('Use a fresh test profile; existing worlds are not overwritten')
address='127.0.0.1:'+str(args.game_port)
init=prepare(root,work,args.database_port,args.database or 'rivet_test',args.game_port)
install_fixtures(args.mods,work,manifest)
(work/'server/config/spark').mkdir(exist_ok=True)
(work/'server/config/spark/config.json').write_text('{"backgroundProfiler":false}')
id=str(uuid.UUID(bytes=hashlib.md5(b'OfflinePlayer:Tester').digest(),version=3));(work/'server/ops.json').write_text(json.dumps([dict(uuid=id,name='Tester',level=4,bypassesPlayerLimit=True)]))
env=os.environ.copy()
java=str(Path(env['JAVA_HOME'])/'bin/java') if 'JAVA_HOME' in env else 'java'
build_or_restore(root,work,init,extra_tasks=() if os.environ.get('RIVET_TEST_RUNTIME') else (':mod:compatibilityTestJar',))
fixture=work/'build/mod/compatibility-tests/rivet-compatibility-tests.jar'
if not fixture.is_file():raise ValueError('Prepared runtime has no compatibility fixtures')
for side in ('client','server'):shutil.copyfile(fixture,work/side/'mods'/fixture.name)
env['MOD_CLASSES']=os.pathsep.join('rivet%%'+str(work/'build'/p) for p in ['mod/classes/java/main','mod/resources/main','mod/classes/java/uiHarness','core/classes/java/main','core/resources/main','api/classes/java/main'])
report=dict(schema=1,status='running',system=platform.system(),machine=platform.machine(),minecraft=manifest['minecraft'],neoforge=manifest['neoforge'],
 java=subprocess.check_output([java,'-version'],stderr=subprocess.STDOUT,text=True).strip(),
 source=json.loads((Path(os.environ['RIVET_TEST_RUNTIME'])/'runtime.json' if os.environ.get('RIVET_TEST_RUNTIME') else work/'build-inputs.json').read_text()),fixtureSha256=hashlib.sha256(fixture.read_bytes()).hexdigest(),fixtures=manifest['fixtures'],scenarios=[])
report_file=work/'compatibility-report.json'
name=None
if not args.database:
 name='rivet-adapters-'+uuid.uuid4().hex[:12];env['POSTGRES_PASSWORD']=secrets.token_hex(24)
 subprocess.run(['docker','run','-d','--name',name,'-p','127.0.0.1:'+str(args.database_port)+':5432','-e','POSTGRES_PASSWORD','-e','POSTGRES_USER=rivet_test','-e','POSTGRES_DB=rivet_test','postgres:18'],env=env,check=True,stdout=subprocess.DEVNULL)
try:
 for i in range(40):
  if args.database:break
  if subprocess.run(['docker','exec',name,'pg_isready','-U','rivet_test'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0:break
  time.sleep(1)
 if name:env['RIVET_TEST_DB_PASSWORD']=env.pop('POSTGRES_PASSWORD')
 for scenario in (args.scenario or ['core','access','waystones','access-server']):
  started=time.monotonic();run=env.copy();servermarkers=[];clientmarkers=[]
  if scenario=='core':
   run.update(RIVET_NUMISMATICS_TEST='bridge',RIVET_NUMISMATICS_ADDRESS=address,RIVET_ALL_ADAPTERS_TEST='true',RIVET_OPTIONAL_ADAPTER_TEST='true');ready='RIVET_NUMISMATICS_TEST_OK';servermarkers=[ready,'RIVET_OPTIONAL_ADAPTER_TEST_OK','RIVET_DUAL_VOICE_TEST_OK'];clientmarkers=['RIVET_NUMISMATICS_CLIENT_OK','RIVET_ALL_ADAPTERS_CLIENT_OK']
  elif scenario=='access':
   run.update(RIVET_COMPAT_SMOKE='bridge',RIVET_COMPAT_ADDRESS=address);ready='RIVET_COMPAT_BRIDGE_READY';servermarkers=[ready];clientmarkers=['RIVET_COMPAT_BRIDGE_OK']
  elif scenario=='waystones':
   run.update(RIVET_WAYSTONES_TEST='true',RIVET_WAYSTONES_ADDRESS=address);ready='Done (';servermarkers=['RIVET_WAYSTONES_SERVER_OK'];clientmarkers=['RIVET_WAYSTONES_CLIENT_OK']
  else:
   run.update(RIVET_COMPAT_SMOKE='present');ready='RIVET_COMPAT_SERVER_OK';servermarkers=[ready]
  slog=work/(scenario+'-server.log');clog=work/(scenario+'-client.log')
  with slog.open('w') as out:
   server=subprocess.Popen(command(work,java,'server'),cwd=work/'server',env=run,stdin=subprocess.PIPE,stdout=out,stderr=subprocess.STDOUT)
   try:
    for i in range(100):
     text=slog.read_text(errors='replace')
     if 'FAILED' in text:raise RuntimeError('Server fixture failed: '+str(slog))
     if ready in text:break
     if server.poll() is not None:raise RuntimeError('Server stopped: '+str(slog))
     time.sleep(1)
    else:raise RuntimeError('Server readiness timeout: '+str(slog))
    if clientmarkers:
     with clog.open('w') as cout:
      client=subprocess.Popen(command(work,java,'client')+['--username','Tester','--width','1280','--height','1024'],cwd=work/'client',env=run,stdout=cout,stderr=subprocess.STDOUT)
      try:
       for attempt in range(180):
        text=clog.read_text(errors='replace')
        if 'RIVET_' in text and 'FAILED' in text:raise RuntimeError('Client fixture failed: '+str(clog))
        if all(marker in text for marker in clientmarkers):break
        if client.poll() is not None:raise RuntimeError('Client stopped: '+str(clog))
        time.sleep(1)
       else:raise RuntimeError('Client timeout: '+str(clog))
      finally:stop(client)
     for marker in clientmarkers:verify(clog,marker)
    else:server.wait(timeout=45)
    for marker in servermarkers:verify(slog,marker)
   finally:
    if server.poll() is None:
     try:
      server.stdin.write(b'stop\n');server.stdin.flush();server.wait(timeout=30)
     except subprocess.TimeoutExpired:
      with (work/(scenario+'-shutdown.txt')).open('w') as dump:
       subprocess.run([str(Path(java).with_name('jstack')),str(server.pid)],stdout=dump,stderr=subprocess.STDOUT,timeout=15)
      try:server.wait(timeout=90)
      except subprocess.TimeoutExpired:
       stop(server)
       raise RuntimeError('Server shutdown timeout: '+str(slog))
     except OSError:
      stop(server)
      raise
    if server.returncode!=0:raise RuntimeError('Server exit '+str(server.returncode)+': '+str(slog))
   report['scenarios'].append(dict(name=scenario,status='passed',seconds=time.monotonic()-started,serverMarkers=servermarkers,clientMarkers=clientmarkers))
   report_file.write_text(json.dumps(report,indent=2)+'\n')
   print('RIVET_SEVEN_SCENARIO_OK '+scenario,flush=True)
 report['status']='passed'
finally:
 if report['status']!='passed':report['status']='failed'
 report_file.write_text(json.dumps(report,indent=2)+'\n')
 if name:subprocess.run(['docker','rm','-f','-v',name],stdout=subprocess.DEVNULL)
