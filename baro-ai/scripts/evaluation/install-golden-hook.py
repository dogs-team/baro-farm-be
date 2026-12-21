"""Add only the cart recipe check to a local shell pre-commit hook."""
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[3]
def git(*args):
    return subprocess.check_output(['git',*args],cwd=root,text=True).strip()

if subprocess.run(['git','config','--get','core.hooksPath'],cwd=root,capture_output=True).returncode!=1:
    raise SystemExit('Check custom hooksPath before installing')
hook = root/git('rev-parse','--git-path','hooks/pre-commit')
if hook.is_symlink():
    raise SystemExit('Refusing to replace linked hook')
original = hook.read_text() if hook.exists() else '#!/bin/sh\n'
script = 'baro-ai/scripts/evaluation/check-golden-staged.sh'
previous = f'sh {script} || exit $?'
command = f'if [ -f {script} ]; then {previous}; fi'
header,_,body = original.partition('\n')
if header not in ('#!/bin/sh','#!/bin/bash','#!/usr/bin/env bash'):
    raise SystemExit('Existing pre-commit is not a supported shell script')
if command not in body.splitlines():
    hook.parent.mkdir(exist_ok=True)
    body = body.removeprefix(previous+'\n')
    updated = header+'\n'+command+'\n'+body
    subprocess.run([header[2:].split()[-1],'-n'],input=updated,text=True,check=True)
    hook.write_text(updated)
    hook.chmod(hook.stat().st_mode | 0o100)
print(hook)
