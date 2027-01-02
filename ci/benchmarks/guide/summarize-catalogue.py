import json, pathlib, statistics, sys
p=pathlib.Path(sys.argv[1])
load=lambda x:json.loads((p/(x+'.json')).read_text())
a=[load(f'baseline-{i}') for i in range(1,4)]
b=[load(f'indexed-{i}') for i in range(1,4)]
build=load('build-index')
for x,y in zip(a,b):
    for k in ('channels','groups','firstGroup','searchTotal','checksum'):
        assert x[k]==y[k],(k,x[k],y[k])
    assert y['hotRecords']<=128
print('# Indexed saved catalogue storage experiment')
print('Same app build, real serialized seed, alternating fresh processes. Storage/query timings, not app UI.')
print(f"Rows {a[0]['channels']}; one-time index construction {build['buildMs']:.1f} ms; original cache {build['cacheBytes']} bytes; sidecar {build['sidecarBytes']} bytes.")
print('| Metric | Eager list | Indexed catalogue |\n|---|---:|---:|')
for k in ('openMs','groupsMs','pagesMs','lookupMs','searchMs'):
    print(f'| {k} | {statistics.median(x[k] for x in a):.2f} | {statistics.median(x[k] for x in b):.2f} |')
for phase in ('afterOpen','after'):
    for k in ('heapKiB','pssKiB'):
        print(f'| {phase} {k} median absolute | {statistics.median(x[phase][k] for x in a)} | {statistics.median(x[phase][k] for x in b)} |')
        print(f'| {phase} {k} delta from settled baseline | {statistics.median(x[phase][k]-x["before"][k] for x in a)} | {statistics.median(x[phase][k]-x["before"][k] for x in b)} |')
for k in ('peakSampledHeapKiB','peakSampledPssKiB'):
    print(f'| Max sampled {k} | {max(x["peaks"][k] for x in a)} | {max(x["peaks"][k] for x in b)} |')
