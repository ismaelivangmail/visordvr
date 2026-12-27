"""Pasa yolox_nano.onnx (Megvii, Apache 2.0) al formato simple que lee Red.java, con pesos de 8 bits."""
import onnx,numpy as np,struct,sys,copy
from onnx import numpy_helper as h
m=onnx.load('nano.onnx');g=m.graph;W={i.name:h.to_array(i) for i in g.initializer}
for n in g.node:
  if n.op_type=='Constant': W[n.output[0]]=h.to_array(n.attribute[0].t)
A=lambda n:{a.name:onnx.helper.get_attribute_value(a) for a in n.attribute}
uso={}
for n in g.node:
  for i in n.input: uso.setdefault(i,[]).append(n)
ids={g.input[0].name:0};o=[];q2={}
def id(x):
  if x not in ids: ids[x]=len(ids)
  return ids[x]
salidas=[];saltar=set();foco=None
for n in g.node:
  t=n.op_type;a=A(n)
  if n.name in saltar: continue
  if t in('Constant','Slice'): continue
  if t=='Conv':
    w=W[n.input[1]];b=W[n.input[2]] if len(n.input)>2 else np.zeros(w.shape[0],np.float32)
    e=np.abs(w).reshape(w.shape[0],-1).max(1)/127;e[e==0]=1;q=np.round(w/e[:,None,None,None]).astype(np.int8);q2[n.input[1]]=(q*e[:,None,None,None]).astype(np.float32)
    o.append(struct.pack('>BHHHHBBBH',1,id(n.input[0]),id(n.output[0]),w.shape[0],w.shape[1],w.shape[2],a['strides'][0],a['pads'][0],a['group'])+e.astype('>f4').tobytes()+b.astype('>f4').tobytes()+q.tobytes())
  elif t=='Sigmoid':
    u=uso[n.output[0]]
    if len(u)==1 and u[0].op_type=='Mul': o.append(struct.pack('>BHH',2,id(n.input[0]),id(u[0].output[0])))
    else: o.append(struct.pack('>BHH',3,id(n.input[0]),id(n.output[0])))
  elif t=='Mul': pass
  elif t=='Add': o.append(struct.pack('>BHHH',4,id(n.input[0]),id(n.input[1]),id(n.output[0])))
  elif t=='MaxPool': assert a['strides'][0]==1; o.append(struct.pack('>BHHB',5,id(n.input[0]),id(n.output[0]),a['kernel_shape'][0]))
  elif t=='Resize': o.append(struct.pack('>BHH',6,id(n.input[0]),id(n.output[0])))
  elif t=='Concat':
    if foco is None: foco=n;o.append(struct.pack('>BHH',7,0,id(n.output[0])));print('foco',[ [x.output[0],[W.get(i).tolist() if i in W else i for i in x.input]] for x in g.node if x.op_type=='Slice'][:8]);continue
    if a['axis'] not in(1,) or any(i not in ids for i in n.input): print('fin en',n.name,a);break
    o.append(struct.pack('>BHB',8,id(n.output[0]),len(n.input))+b''.join(struct.pack('>H',id(i)) for i in n.input))
  elif t=='Reshape': salidas.append(id(n.input[0]))
print('operaciones',len(o),'tensores',len(ids),'salidas',salidas)
open('red.bin','wb').write(b'VRED'+struct.pack('>HH',len(ids),len(o))+b''.join(o)+struct.pack('>B',len(salidas))+b''.join(struct.pack('>H',s) for s in salidas))
m2=copy.deepcopy(m)
for i in m2.graph.initializer:
  if i.name in q2: i.CopyFrom(h.from_array(q2[i.name],i.name))
onnx.save(m2,'nano8.onnx')
