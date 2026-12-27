"""Extract the public clap grammar and help text from the pinned Linux oracle.

The product only consumes the checked-in data, never the Rust CLI. The test
runner restores the data independently on both release architectures.
"""
import argparse
import base64
import gzip
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
CONTRACT = ROOT / 'upstream/codex/cli.json'
VERSION = json.loads((CONTRACT.parent/'release.json').read_text())['version']
OPTIONS = re.compile(r'^  (?:-(\w), |    )--([\w-]+)(?: +(<[^>]+>)(\.\.\.)?)?',re.M)
REPEAT = {'config','enable','disable','image','add-dir','env','sparse','sandbox-state-readable-root'}

def extract(binary, home):
    env = {'PATH':'/usr/local/bin:/usr/bin:/bin','NO_COLOR':'1','LANG':'C.UTF-8',
           'HOME':str(home),'CODEX_HOME':str(home)}
    def read(*args):
        return subprocess.run([binary,*args],stdout=subprocess.PIPE,stderr=subprocess.PIPE,
            text=True,timeout=15,env=env,stdin=subprocess.DEVNULL,cwd=home,check=True).stdout.rstrip()
    assert read('--version') == 'codex-cli '+VERSION
    result = dict(source='OpenAI Codex rust-v'+VERSION+' (Apache-2.0)',switches={},values={},many={},commands={})
    def visit(path):
        key = ' '.join(path)
        long = read(*path,'--help')
        short = read(*path,'-h')
        section = re.search(r'^Commands:\n((?:^  .+\n)+)',long,re.M)
        names = re.findall(r'^  ([a-z0-9][a-z0-9_-]*) +',section[1],re.M) if section else []
        options = {}
        for abbreviation,name,value,_ in OPTIONS.findall(long):
            kind = 'many' if name in REPEAT else ('values' if value else 'switches')
            assert name not in options and not any(name in result[k] for k in ('switches','values','many') if k!=kind)
            result[kind][name] = True
            options[name] = abbreviation
        assert 'help' in options, key
        children = [n for n in names if n!='help']
        result['commands'][key] = dict(children=children,options=options,help=long,short=short)
        for name in children:
            visit([*path,name])
    visit([])
    # A clap completion script contains more than the displayed command tree
    # (value hints, positional arguments and subcommand-specific aliases).
    # Store it losslessly. On verification compare the script, not zlib output.
    completions = {}
    for shell in ('bash','elvish','fish','powershell','zsh'):
        data = subprocess.run([binary,'completion',shell],cwd=home,env=env,check=True,
            stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=10).stdout
        assert 0 < len(data) < 512 * 1024 and str(home).encode() not in data
        completions[shell] = base64.b64encode(gzip.compress(data,mtime=0)).decode('ascii')
    return result,completions

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--write',action='store_true')
    args = parser.parse_args()
    with TemporaryDirectory() as home:
        result,completions = extract(os.environ.get('CODEX_ORACLE','/usr/local/bin/codex'),Path(home))
    completion_file = CONTRACT.with_name("completion.json")
    if args.write:
        completion_file.write_text(json.dumps(completions,indent=2)+'\n')
        CONTRACT.write_text(json.dumps(result,indent=2,ensure_ascii=False)+'\n')
    else:
        scripts=json.loads(completion_file.read_text())
        def uncompress(s):
            return gzip.decompress(base64.b64decode(s,validate=True))
        assert scripts.keys()==completions.keys()
        for key,value in completions.items():
            assert uncompress(value)==uncompress(scripts[key]),'completion drift in '+key
        fixture=json.loads(CONTRACT.read_text())
        for k in result['commands'].keys() | fixture['commands'].keys():
            assert result['commands'].get(k)==fixture['commands'].get(k), 'release CLI drift in '+k
        assert result == fixture
    print('Verified',len(result['commands']),'command paths,',
          sum(len(result[k]) for k in ('switches','values','many')),'distinct long options,',
          sum(len(d['options']) for d in result['commands'].values()),'option placements')

if __name__=='__main__':
    main()
