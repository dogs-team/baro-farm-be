"""One operator-approved evaluation per ID, independent of API credentials."""
from decimal import Decimal
import json
import os
from pathlib import Path
import re

from .evidence import ROOT, digest, read

LEDGER = ROOT/".evaluation-local"/"paid-ledger"


def authorize(scope, inputs, directory=None):
    fingerprint = digest(inputs)
    hint = f'BARO_EVAL_APPROVAL required: scope={scope} inputs={fingerprint}'
    try:
        approval = read(Path(os.environ['BARO_EVAL_APPROVAL']))
    except (KeyError, OSError, ValueError) as exc:
        raise ValueError(hint) from exc
    if (not isinstance(approval,dict) or approval.get('scope')!=scope or
            approval.get('inputs')!=fingerprint):
        raise ValueError(hint)
    return Budget(approval, directory or LEDGER)


def amount(value):
    if type(value) not in (float,int):
        raise ValueError('invalid cost')
    cost = Decimal(str(value))
    if not cost.is_finite() or cost<0:
        raise ValueError('invalid cost')
    return cost


class Budget:
    def __init__(self, approval, directory):
        self.limit = approval.get('maxCalls')
        self.stop = amount(approval.get('stopUSD'))
        run = approval.get('id')
        if (not isinstance(run,str) or not re.fullmatch('[a-zA-Z0-9_-]{1,96}',run)
                or type(self.limit)!=int or self.limit<1 or not self.stop):
            raise ValueError('invalid approval')
        self.calls = self.unknown = self.pending = 0
        self.spent = Decimal(0)
        directory.mkdir(parents=True,exist_ok=True)
        self.file = directory/(run+'.jsonl')
        try:
            with self.file.open('x') as out:
                keys = ('id','scope','inputs','maxCalls','stopUSD')
                print(json.dumps({k:approval[k] for k in keys}),file=out)
        except FileExistsError as exc:
            raise ValueError('approval already used') from exc

    def log(self):
        with self.file.open('a') as out:
            print(json.dumps(dict(calls=self.calls, pending=self.pending,
                                  unknown=self.unknown, knownUSD=str(self.spent))),file=out)

    def reserve(self, size):
        if (type(size)!=int or size<1 or self.pending or self.calls+size>self.limit
                or self.spent>=self.stop):
            raise ValueError('paid budget reached or pending requests')
        self.pending = size
        self.log()

    def record(self, costs):
        if not 0<len(costs)<=self.pending:
            raise ValueError('missing or unexpected model calls')
        self.spent += sum(amount(c) for c in costs if c is not None)
        self.unknown += costs.count(None)
        self.calls += len(costs)
        self.pending = 0
        self.log()
