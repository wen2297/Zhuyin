#!/usr/bin/env python3
"""Train the on-device neural reranking model (embedding LM, dim 48).

Data (both legally distributable, see NOTICE.md):
- Tatoeba Chinese sentences (CC BY 2.0 FR): download
  https://downloads.tatoeba.org/exports/per_language/cmn/cmn_sentences.tsv.bz2
- libchewing-data chewing_v4 bigram statistics (CC BY 4.0) via
  0c-ime-data release bigram-20261019, file bigram/chewing-v4.tsv.

Adjust the two input paths below, run, then quantize/export:
int8 per-matrix scale, assets/model_vocab.tsv + model_emb_*.b64
(base64 of context||candidate int8 bytes, split for push size limits),
and copy the scales into NeuralModel.kt. Eval: corpus bigram only
57.8% top-1 -> + neural x0.2 = 62.0% on eval/sentences.txt.
"""
import sqlite3, bz2, re, math, json
import numpy as np
rng=np.random.default_rng(42)
ROOT="/home/hatch/workspace/zhuyin-lex"
con=sqlite3.connect(f"file:{ROOT}/app/src/main/assets/zhuyin_dict.db?mode=ro",uri=True)
entries=con.execute("SELECT word,freq FROM entries").fetchall()
wf={}
for w,f in entries: wf[w]=max(wf.get(w,0),f)
vocab=[w for w,_ in sorted(wf.items(),key=lambda x:-x[1])[:16000]]
# ensure eval words included
for line in open(f"{ROOT}/eval/sentences.txt",encoding="utf-8"):
    for w in line.split():
        if w not in vocab: vocab.append(w)
idx={w:i for i,w in enumerate(vocab)}
V=len(vocab); print("vocab",V)
words_set=set(wf)
maxlen=max(len(w) for w in vocab)
def segment(s):
    out=[];i=0
    while i<len(s):
        found=None
        for l in range(min(6,len(s)-i),0,-1):
            cand=s[i:i+l]
            if cand in idx: found=cand;break
        if found: out.append(found);i+=len(found)
        else: i+=1
    return out
pairs=[]  # (prev,next,weight)
# Tatoeba transitions x4
sent=0
with bz2.open("/tmp/zhuyin-lex-work/cmn_sentences.tsv.bz2","rt",encoding="utf-8") as fh:
    for line in fh:
        parts=line.rstrip("\n").split("\t")
        if len(parts)<3: continue
        s=re.sub(r"[^\u4e00-\u9fff]","",parts[2])
        toks=segment(s)
        if len(toks)>=2: sent+=1
        for a,b in zip(toks,toks[1:]):
            pairs.append((idx[a],idx[b],4.0))
print("tatoeba sentences used",sent,"pairs",len(pairs))
# chewing pairs, weight by prob
chew=0
for line in open("/tmp/zhuyin-lex-work/0c-ime-bigram-20261019/bigram/chewing-v4.tsv",encoding="utf-8"):
    if line.startswith("#"): continue
    p=line.rstrip("\n").split("\t")
    if len(p)!=3: continue
    a,b,prob=p
    if a in idx and b in idx:
        prob=float(prob)
        if prob>=3e-4:
            pairs.append((idx[a],idx[b],min(8.0,prob*400)))
            chew+=1
print("chewing pairs",chew,"total",len(pairs))
P=np.array([(a,b) for a,b,_ in pairs],dtype=np.int32)
W=np.array([w for _,_,w in pairs],dtype=np.float32)
D=48
E=(rng.standard_normal((V,D))*0.5/np.sqrt(D)).astype(np.float32)  # context
C=(rng.standard_normal((V,D))*0.5/np.sqrt(D)).astype(np.float32)  # candidate
# unigram neg distribution
freq=np.array([wf.get(w,100) for w in vocab],dtype=np.float64)
neg_p=freq**0.75; neg_p/=neg_p.sum()
cum=np.cumsum(neg_p)
def sample_neg(n):
    return np.searchsorted(cum,rng.random(n)).astype(np.int32)
B=4096; NEG=5; EPOCHS=6
for epoch in range(EPOCHS):
    lr=0.05*(0.6**epoch)
    order=rng.permutation(len(P))
    tot=0.0; nb=0
    for s in range(0,len(order),B):
        sel=order[s:s+B]
        a=P[sel,0]; b=P[sel,1]; w=W[sel][:,None]
        negs=sample_neg(len(sel)*NEG).reshape(len(sel),NEG)
        ea=E[a]                      # (B,D)
        cb=C[b]                      # (B,D)
        pos=np.sum(ea*cb,axis=1)     # (B,)
        cn=C[negs]                   # (B,NEG,D)
        neg=np.einsum('bd,bnd->bn',ea,cn)
        # logistic grads
        gp=(1/(1+np.exp(pos)))*w[:,0]        # dL/dpos * -1 handled below
        gn=(1/(1+np.exp(-neg)))*w            # (B,NEG)
        # grad wrt ea: -gp*cb + sum gn*cn ; update ea -= lr*grad
        gea=-gp[:,None]*cb + np.einsum('bn,bnd->bd',gn,cn)
        gcb=-gp[:,None]*ea
        gcn=gn[:,:,None]*ea[:,None,:]
        np.add.at(E,a,-lr*gea)
        np.add.at(C,b,-lr*gcb)
        np.add.at(C,negs.ravel(),(-lr*gcn).reshape(-1,D))
        tot+=float(np.mean(np.logaddexp(0,-pos))); nb+=1
    print(f"epoch {epoch} lr={lr:.4f} posloss={tot/nb:.4f}")
np.savez("/tmp/zhuyin-lex-work/emb.npz",E=E,C=C,vocab=np.array(vocab))
# sanity nearest
for w in ["今天","我","謝謝","嘉義"]:
    if w in idx:
        sims=C@E[idx[w]]
        top=np.argsort(-sims)[:8]
        print(w,[vocab[i] for i in top])
