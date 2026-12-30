package dev.rsl.logic;

import dev.rsl.lang.Ast;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Values;

import java.math.BigInteger;
import java.util.*;

import static dev.rsl.logic.Synthesizer.error;

/** Hash-consed, single-bit NAND graph. Register reads are roots, never recursive assignments. */
final class LogicGraph {
    record Node(String kind, String name, int a, int b, Ast.Node origin) {}
    /** Tuple fields retain their own types, even when their wires occupy one flat pin list. */
    record Width(int bits,boolean bool,boolean bus,List<Width> fields) {
        Width(int bits,boolean bool,boolean bus) { this(bits,bool,bus,List.of()); }
        Width(int bits,boolean bool) { this(bits,bool,false); }
        static final Width BOOL=new Width(1,true);
        static Width tuple(List<Width> fields) {
            return new Width(fields.stream().mapToInt(Width::bits).sum(),false,false,List.copyOf(fields));
        }
        boolean tuple() { return !fields.isEmpty(); }
        static Width field(Width hint,int index) {
            return hint!=null && index<hint.fields.size()?hint.fields.get(index):null;
        }
        @Override public String toString() {
            if(tuple())return "("+String.join(", ",fields.stream().map(Width::toString).toList())+")";
            return bool?"Bool":(bus?"Bus<":"Bits<")+bits+">";
        }
    }
    record Word(Width type, List<Integer> bits) {
        Word { bits=List.copyOf(bits); }
        static Word tuple(List<Word> fields) {
            var layout=Width.tuple(fields.stream().map(Word::type).toList());
            return new Word(layout,fields.stream().flatMap(w->w.bits.stream()).toList());
        }
        Word field(int index,Ast.Node where) {
            if(index<0 || index>=type.fields.size())throw error(where,"LOGIC_INDEX "+type+" 无成员 ["+index+"]");
            int offset=0;
            for(int i=0;i<index;i++)offset+=type.fields.get(i).bits;
            Width field=type.fields.get(index);
            return new Word(field,bits.subList(offset,offset+field.bits));
        }
        int bit(int i) { return bits.get(i); }
        int extended(int i) { return i<bits.size()?bit(i):0; }
        int single(Ast.Node loc) {
            if(!type.bool)throw error(loc,"LOGIC_TYPE 需要 Bool，实际 "+type);
            return bits.getFirst();
        }
    }
    record Sink(String name, int id, Ast.Node origin) {}
    record Rom(String name,Ast.Span source,List<Integer> address,List<Integer> data,List<BigInteger> words) {
        Rom remap(int[] ids) {
            return new Rom(name,source,address.stream().map(i->ids[i]).toList(),data.stream().map(i->ids[i]).toList(),words);
        }
    }
    record Selector(int condition,int whenTrue,int whenFalse,int result,Ast.Span source) {}
    private record Def(Ast.Expr expr, Width type, Ast.Node origin,boolean mapped) {}
    private record Driver(String key,int offset) {}
    record Target(String name,List<Integer> indices,boolean indexed) {}
    private record Pair(int a, int b) {}

    final List<Node> nodes=new ArrayList<>();
    final List<Sink> outputs=new ArrayList<>();
    final List<Selector> selectors=new ArrayList<>();
    final List<Rom> roms=new ArrayList<>();
    private BitSet privateGates=new BitSet();
    List<LogicOrigins.Symbol> symbols;
    final Map<String,Ast.Port> ports;
    final Map<String,PortContracts.Channel> channels;
    final Map<String,Object> params;
    private final Map<Pair,Integer> common=new HashMap<>();
    private final Map<String,Def> defs=new LinkedHashMap<>();
    private final Map<String,Driver[]> drivers=new LinkedHashMap<>();
    private final Map<String,Word> values=new LinkedHashMap<>();
    private final Map<String,List<Ast.Binding>> stateTables=new LinkedHashMap<>();
    private final LinkedHashSet<String> visiting=new LinkedHashSet<>();
    private final Map<Driver,Integer> references=new LinkedHashMap<>();
    private final BitSet unresolved=new BitSet();
    private boolean bound;

    /** Reopen a checked netlist. Layout reads these lists directly and never rebinds source expressions. */
    LogicGraph(Synthesizer.Prepared checked,Map<String,Object> params) {
        this.ports=checked.ports();
        this.channels=checked.channels();
        this.params=params;
        for(var n:checked.nodes())nodes.add(new Node(n.kind(),n.name(),n.a(),n.b(),new Ast.Name(n.name(),n.source())));
        for(var o:checked.outputs())outputs.add(new Sink(o.name(),o.id(),new Ast.Name(o.name(),o.source())));
        selectors.addAll(checked.selectors());
        if(checked.roms()!=null)roms.addAll(checked.roms());
        symbols=checked.symbols();
        bound=true;
    }

    LogicGraph(Ast.Block logic, Map<String,Ast.Port> ports, Map<String,Object> params,
               Map<String,PortContracts.Channel> channels) {
        this.ports=ports;
        this.channels=channels;
        this.params=params;
        nodes.add(new Node("constant","0",-1,-1,logic));
        nodes.add(new Node("constant","1",-1,-1,logic));
        for(var p:ports.values()) {
            var type=width(p.type(),p);
            if(p.direction().equals("input"))root(p.name(),type,p,"input");
            else if(p.direction().equals("output"))drivers.put(p.name(),new Driver[type.bits]);
            else throw error(p,"LOGIC_DIRECTION 双向逻辑口需要显式仲裁 "+p.name());
        }
        for(var stmt:logic.body()) {
            if(stmt instanceof Ast.Assign a) {
                defineOutput(a);
            } else if(stmt instanceof Ast.Binding b) {
                if(b.kind().equals("state")) {
                    if(b.type()==null)throw error(b,"REGISTER_TYPE 显式状态需要声明位宽");
                    if (Eval.base(b.type()).equals("Array")) {
                        var rows=new ArrayList<Ast.Binding>();
                        String type=Eval.typeArgs(b.type()).getFirst();
                        var items=((Ast.ArrayLiteral)b.value()).items();
                        for (int i=0;i<items.size();i++)
                            rows.add(new Ast.Binding("state",b.name()+"["+i+"]",type,items.get(i),b.span()));
                        stateTables.put(b.name(),List.copyOf(rows));
                    }
                    for (var row:registers(b)) root(row.name(),width(row.type(),row),row,"register");
                } else if(Set.of("let","const").contains(b.kind())) {
                    define(b.name(),b.value(),b.type()==null?null:width(b.type(),b),b,false);
                } else throw error(b,"LOGIC_BINDING "+b.kind());
            } else if(!(stmt instanceof Ast.Block b && Set.of("timing","on").contains(b.kind())))
                throw error(stmt,"LOGIC_STATEMENT 缺少物理实现");
        }
        for(var p:ports.values())if(p.direction().equals("output")) {
            var type=PortContracts.type(p.type(),params);
            for(int i=0;i<type.width();i++) {
                var drive=driver(p.name(),i,p);
                Word value=named(drive.key,p);
                outputs.add(new Sink(type.label(p.name(),i),value.bit(drive.offset),defs.get(drive.key).expr));
            }
        }
        for(var entry:defs.entrySet())named(entry.getKey(),entry.getValue().origin);
        if(outputs.isEmpty())throw error(logic,"UNDRIVEN_OUTPUT 没有可观测的输出");
        if(!references.isEmpty())bindOutputs();
        bound=true;
    }

    Width width(String name, Ast.Node where) {
        if(where instanceof Ast.Binding b && b.kind().equals("let") && Eval.base(name).equals("Tuple"))
            return Width.tuple(Eval.typeArgs(name).stream().map(t->width(t,where)).toList());
        var t=PortContracts.type(name,params);
        if(where instanceof Ast.Binding b && b.kind().equals("state") && (t.bus() || t.name().startsWith("Signal<")))
            throw error(where,"REGISTER_TYPE 状态须声明 Bool、Bit 或 Bits<N> 载荷");
        if(t.medium()!=PortContracts.Medium.DIGITAL && t.medium()!=PortContracts.Medium.CLOCK &&
                t.medium()!=PortContracts.Medium.PULSE)
            throw error(where,"LOGIC_TYPE 缺少载荷 "+name+" 的门实现");
        if(t.medium()==PortContracts.Medium.CLOCK || t.medium()==PortContracts.Medium.PULSE) {
            if(!(where instanceof Ast.Port p) || !p.direction().equals("input"))
                throw error(where,"LOGIC_TYPE "+name+" 不能作为普通逻辑载荷");
        }
        return new Width(t.width(),!t.bundle() && !t.payload().equals("Bit"),t.bus());
    }

    private void root(String base,Width type,Ast.Node where,String kind) {
        if(values.containsKey(base)||defs.containsKey(base) || (kind.equals("register")&&ports.containsKey(base)))
            throw error(where,"DUPLICATE "+base);
        var ids=new ArrayList<Integer>();
        var port=where instanceof Ast.Port p ? PortContracts.type(p.type(),params) : null;
        for(int i=0;i<type.bits;i++) {
            ids.add(nodes.size());
            String pin=port==null ? (type.bool ? base : base+"["+i+"]") : port.label(base,i);
            nodes.add(new Node(kind,pin,-1,-1,where));
        }
        values.put(base,new Word(type,ids));
    }

    private void define(String name,Ast.Expr expr,Width type,Ast.Node where,boolean mapped) {
        if(values.containsKey(name) || (where instanceof Ast.Binding && ports.containsKey(name))
                || defs.putIfAbsent(name,new Def(expr,type,where,mapped))!=null)
            throw error(where,"MULTI_DRIVER "+name);
    }

    static String targetName(Ast.Expr e) {
        if(e instanceof Ast.Index i && i.indices().size()==1)e=i.target();
        if(e instanceof Ast.Name n)return n.name();
        throw error(e,"LOGIC_TARGET 需要端口名或静态位索引");
    }

    List<Ast.Binding> registers(Ast.Binding state) {
        return stateTables.getOrDefault(state.name(),List.of(state));
    }

    /** Read the resolved lanes only after output references have been rebound. */
    List<Word> resolvedWords(String name) {
        var table=stateTables.get(name);
        if(table!=null)return table.stream().map(row->values.get(row.name())).toList();
        return List.of(values.get(name));
    }

    private Ast.Binding row(String name,Ast.Expr index) {
        var rows=stateTables.get(name);
        int position=constant(index);
        if (position<0 || position>=rows.size())
            throw error(index,"LOGIC_INDEX "+name+"["+position+"] 超出 0..<"+rows.size());
        return rows.get(position);
    }

    /** Keep ownership on the whole declaration, then check the expanded word as a scalar register. */
    Ast.Assign registerWrite(String name,Ast.Assign update) {
        if (!stateTables.containsKey(name)) return update;
        if (!(update.target() instanceof Ast.Index i) || !(i.target() instanceof Ast.Name) || i.indices().size()!=1)
            throw error(update.target(),"REGISTER_WORD "+name+" 仅可按生成期下标写入整字");
        Ast.Binding selected=row(name,i.indices().getFirst());
        return new Ast.Assign(new Ast.Name(selected.name(),i.span()),update.value(),update.span());
    }

    Target target(Ast.Expr e,Width type) {
        var name=targetName(e);
        if(e instanceof Ast.Index i)return new Target(name,indices(type,i.indices().getFirst(),i),true);
        return new Target(name,java.util.stream.IntStream.range(0,type.bits).boxed().toList(),false);
    }

    private void defineOutput(Ast.Assign a) {
        String name=targetName(a.target());
        Ast.Port p=ports.get(name);
        if(p==null || !p.direction().equals("output"))
            throw error(a.target(),"LOGIC_OUTPUT 需要已声明的输出 "+name);
        Width type=width(p.type(),p);
        Target target=target(a.target(),type);
        String key=target.indexed?name+target.indices:name;
        var lanes=drivers.get(name);
        for(int i=0;i<target.indices.size();i++) {
            int bit=target.indices.get(i);
            if(lanes[bit]!=null)throw error(a,"MULTI_DRIVER "+PortContracts.type(p.type(),params).label(name,bit)+" 已由 "+
                    defs.get(lanes[bit].key).origin.span().location()+" 驱动");
            lanes[bit]=new Driver(key,i);
        }
        Width need=target.indexed?new Width(target.indices.size(),false):type;
        define(key,a.value(),need,a,target.indexed || a.value() instanceof Ast.Index);
    }

    private Driver driver(String name,int i,Ast.Node where) {
        var drive=drivers.get(name)[i];
        if(drive==null)throw error(where,"UNDRIVEN_OUTPUT "+PortContracts.type(ports.get(name).type(),params).label(name,i));
        return drive;
    }

    private Word readOutput(String name,List<Integer> selected,Ast.Node where) {
        var port=ports.get(name);
        Width t=width(port.type(),where);
        var type=PortContracts.type(port.type(),params);
        List<Integer> result=new ArrayList<>();
        for(int i:selected) {
            Driver d=driver(name,i,where);
            if(bound)result.add(values.get(d.key).bit(d.offset));
            else result.add(references.computeIfAbsent(d,key->{
                int id=nodes.size();
                nodes.add(new Node("reference",type.label(name,i),-1,-1,where));
                unresolved.set(id);
                return id;
            }));
        }
        return new Word(where instanceof Ast.Index ? new Width(selected.size(),false):t,result);
    }

    /** A slice can read earlier pins of the same slice. Resolve the actual bit edges before declaring a cycle. */
    private void bindOutputs() {
        List<Node> original=List.copyOf(nodes);
        int[] ids=new int[original.size()];
        Arrays.fill(ids,-1);
        int[] targets=new int[original.size()];
        references.forEach((driver,id)->targets[id]=values.get(driver.key).bit(driver.offset));
        var unshared=privateGates;
        privateGates=new BitSet();
        nodes.clear();
        common.clear();
        unresolved.clear();
        references.clear();
        class Order {
            final Set<String> path=new LinkedHashSet<>();
            int visit(int id) {
                if(ids[id]>=0)return ids[id];
                var node=original.get(id);
                return ids[id]=switch(node.kind) {
                    case "reference" -> {
                        if(!path.add(node.name))throw error(node.origin,"COMBINATIONAL_LOOP "+
                                String.join(" -> ",path)+" -> "+node.name);
                        int source=visit(targets[id]);
                        path.remove(node.name);
                        yield source;
                    }
                    case "nand" -> unshared.get(id)?decoder(visit(node.a),visit(node.b),node.origin)
                            :gate(visit(node.a),visit(node.b),node.origin);
                    default -> {
                        nodes.add(node);
                        yield nodes.size()-1;
                    }
                };
            }
            Word word(Word value) {
                return new Word(value.type,value.bits.stream().map(i->ids[i]).toList());
            }
        }
        var order=new Order();
        for(int i=0;i<ids.length;i++)order.visit(i);
        values.replaceAll((key,word)->order.word(word));
        roms.replaceAll(rom->rom.remap(ids));
        outputs.replaceAll(o->new Sink(o.name,ids[o.id],o.origin));
        selectors.replaceAll(s->new Selector(ids[s.condition],ids[s.whenTrue],ids[s.whenFalse],ids[s.result],s.source));
    }

    Word named(String name,Ast.Node where) {
        Word cached=values.get(name);
        if(cached!=null)return cached;
        var def=defs.get(name);
        if(def==null)throw error(where,"LOGIC_NAME "+name);
        if(!visiting.add(name))throw error(where,"COMBINATIONAL_LOOP "+String.join(" -> ",visiting)+" -> "+name);
        Word result=expr(def.expr,def.type);
        if(def.mapped && def.type!=null && result.type.bus!=def.type.bus && !result.type.tuple() && !result.type.bool
                && !def.type.bool && result.type.bits==def.type.bits)result=new Word(def.type,result.bits);
        require(result,def.type,def.origin);
        visiting.remove(name);
        values.put(name,result);
        return result;
    }

    static void require(Word value,Width type,Ast.Node where) {
        if(type!=null && (value.type.tuple() || type.tuple()) && !type.equals(value.type))
            throw error(where,"LOGIC_TUPLE 需要 "+type+"，实际 "+value.type+"，元组须按成员类型匹配");
        if(type!=null && type.bus!=value.type.bus)
            throw error(where,"PORT_MAPPING "+value.type+" 与 "+type+" 需要显式有序切片声明通道映射");
        if(type!=null && !type.equals(value.type))
            throw error(where,"LOGIC_WIDTH 需要 "+type+"，实际 "+value.type+"。缩窄时显式切片或使用 addWrap");
    }

    int nand(int a,int b,Ast.Node origin) {
        // Folding an unresolved operand could hide a physical feedback path.
        if(unresolved.get(a)||unresolved.get(b))return gate(a,b,origin);
        if(a==0||b==0)return 1;
        if(a==1&&b==1)return 0;
        if(a==1)a=b;
        if(b==1)b=a;
        Node n=nodes.get(a);
        if(a==b && n.kind.equals("nand") && n.a==n.b)return n.a;
        return gate(a,b,origin);
    }

    private int gate(int a,int b,Ast.Node origin) {
        Pair key=new Pair(Math.min(a,b),Math.max(a,b));
        return common.computeIfAbsent(key,k->{
            int id=nodes.size();
            if(unresolved.get(a)||unresolved.get(b))unresolved.set(id);
            nodes.add(new Node("nand","g"+id,k.a,k.b,origin));
            return id;
        });
    }

    int not(int a,Ast.Node e) { return nand(a,a,e); }
    int and(int a,int b,Ast.Node e) { return not(nand(a,b,e),e); }
    int or(int a,int b,Ast.Node e) { return nand(not(a,e),not(b,e),e); }
    int xor(int a,int b,Ast.Node e) {
        if(a==b && !unresolved.get(a))return 0;
        if(a==0 || b==0)return a+b;
        if(a==1||b==1)return not(a==1?b:a,e);
        int both=nand(a,b,e);
        return nand(nand(a,both,e),nand(b,both,e),e);
    }
    private int select(int cond,int t,int f,Ast.Node e) {
        int id=gate(gate(cond,t,e),gate(gate(cond,cond,e),f,e),e);
        selectors.add(new Selector(cond,t,f,id,e.span()));
        return id;
    }

    private static Word bool(int id) { return new Word(Width.BOOL,List.of(id)); }
    private static Word number(BigInteger n,Width hint,Ast.Node e) {
        if(hint==null)throw error(e,"LOGIC_CONSTANT 整数字面量 "+n+" 缺少位宽");
        if(hint.bool || hint.bus || hint.tuple() || n.signum()<0 || n.bitLength()>hint.bits)
            throw error(e,"LOGIC_CONSTANT "+n+" 不能表示为 "+hint);
        var bits=new ArrayList<Integer>();
        for(int i=0;i<hint.bits;i++)bits.add(n.testBit(i)?1:0);
        return new Word(hint,bits);
    }

    private Object constantValue(Ast.Expr e) {
        return switch(e) {
            case Ast.Literal n -> Values.literal(n);
            case Ast.Name n when params.containsKey(n.name()) -> params.get(n.name());
            default -> throw error(e,"LOGIC_INDEX 需要常量位下标");
        };
    }

    private int constant(Ast.Expr e) {
        Object value=constantValue(e);
        try { return Values.integer(value); }
        catch(IllegalArgumentException ex) { throw error(e,"LOGIC_INDEX "+ex.getMessage()); }
    }

    private List<Integer> indices(Width type,Ast.Expr bit,Ast.Node where) {
        Object key=constantValue(bit);
        var selected=key instanceof Eval.Range r && !r.time() ? r.values() : List.of(constant(bit));
        if(type.bool || selected.isEmpty())throw error(where,"LOGIC_INDEX "+type+" 需要非空位序列");
        for(int i:selected)if(i<0 || i>=type.bits)throw error(where,"LOGIC_INDEX "+type+"["+i+"]");
        return selected;
    }

    private boolean needsContext(Ast.Expr e) {
        if(e instanceof Ast.Tuple t)return t.items().stream().anyMatch(this::needsContext);
        return e instanceof Ast.Literal n && n.kind().equals("int") ||
                e instanceof Ast.Name v && params.get(v.name()) instanceof Values.IntLiteral;
    }
    private Word[] pair(Ast.Expr left,Ast.Expr right,Width hint) {
        if(left instanceof Ast.Tuple a && right instanceof Ast.Tuple b && a.items().size()==b.items().size()) {
            var first=new ArrayList<Word>();
            var second=new ArrayList<Word>();
            for(int i=0;i<a.items().size();i++) {
                Word[] members=pair(a.items().get(i),b.items().get(i),Width.field(hint,i));
                first.add(members[0]);
                second.add(members[1]);
            }
            return new Word[]{Word.tuple(first),Word.tuple(second)};
        }
        if(needsContext(left) && !needsContext(right)) {
            Word y=expr(right,hint);
            return new Word[]{expr(left,y.type),y};
        }
        Word x=expr(left,hint);
        return new Word[]{x,expr(right,x.type)};
    }

    private Word constantWord(Object value,Width hint,Ast.Name name) {
        if(value instanceof Boolean b)return bool(b?1:0);
        if(value instanceof Values.Bits b)return number(b.value(),new Width(b.width(),false),name);
        if(value instanceof Values.IntLiteral n)return number(n.value(),hint,name);
        if(value instanceof List<?> items && Eval.typeOf(value).startsWith("(")) {
            var fields=new ArrayList<Word>();
            for(int i=0;i<items.size();i++)fields.add(constantWord(items.get(i),Width.field(hint,i),name));
            return Word.tuple(fields);
        }
        if(value!=null)throw error(name,"LOGIC_TYPE 普通数值不能隐式转成布尔或位组");
        throw error(name,"LOGIC_NAME "+name.name());
    }

    private Word readWord(Ast.Call call) {
        Ast.Expr source=call.args().getFirst().value(), address=call.args().get(1).value();
        Ast.Expr fallback=call.args().getLast().value();
        if (!(source instanceof Ast.Name name)) throw error(source,"WORD_TABLE 需要只读表或状态字阵列");
        var rows=new ArrayList<Word>();
        if (stateTables.containsKey(name.name())) {
            for (var row:stateTables.get(name.name())) rows.add(named(row.name(),name));
        } else {
            for (Object value:LogicExpansion.words(params.get(name.name()),name))
                rows.add(constantWord(value,null,name));
        }
        Word index=expr(address,null);
        if (index.type.bool || index.type.tuple() || index.type.bus)
            throw error(address,"WORD_ADDRESS 需要 Bits<A>，得到 "+index.type);
        Width type=rows.getFirst().type;
        Word other=expr(fallback,type);
        require(other,type,fallback);
        // A complete physical bank may change every word without changing its interface.
        // Keep its reference gates separate from surrounding logic even for a blank image.
        if(!stateTables.containsKey(name.name()) && rows.size()==GridRom.WORDS &&
                index.type.bits==GridRom.ADDRESS && type.bits==GridRom.BITS &&
                nodes.stream().anyMatch(n->n.kind().equals("register")))
            return fixedBank(name,index,rows,type,call);
        // A low-to-high mux tree has no padded bank. An absent sibling selects the fallback.
        int reachable=BigInteger.ONE.shiftLeft(index.type.bits).min(BigInteger.valueOf(rows.size())).intValueExact();
        rows.subList(reachable,rows.size()).clear();
        int level=0;
        while (rows.size()>1) {
            var next=new ArrayList<Word>();
            for (int i=0;i<rows.size();i+=2) {
                Word lo=rows.get(i), hi=i+1<rows.size()?rows.get(i+1):other;
                next.add(choose(index.bit(level),hi,lo,call));
            }
            rows=next;
            level++;
        }
        // A single shared high-bit test handles arbitrarily wide addresses without truncation.
        if (level==index.type.bits) return rows.getFirst();
        return choose(anyHigh(index,level,index.type.bits,call),other,rows.getFirst(),call);
    }

    private int decoder(int a,int b,Ast.Node source) {
        int id=nodes.size();
        privateGates.set(id);
        if(unresolved.get(a)||unresolved.get(b))unresolved.set(id);
        nodes.add(new Node("nand","g"+id,a,b,source));
        return id;
    }

    private Word fixedBank(Ast.Name table,Word index,List<Word> rows,Width type,Ast.Call call) {
        var words=rows.stream().map(row->{
            BigInteger value=BigInteger.ZERO;
            for(int i=0;i<type.bits;i++)if(row.bit(i)==1)value=value.setBit(i);
            return value;
        }).toList();
        for(int bit=0;bit<index.type.bits;bit++) {
            int select=index.bit(bit),negated=decoder(select,select,call);
            var next=new ArrayList<Word>();
            for(int i=0;i<rows.size();i+=2) {
                var code=new ArrayList<Integer>();
                for(int j=0;j<type.bits;j++) {
                    int low=decoder(negated,rows.get(i).bit(j),call);
                    int high=decoder(select,rows.get(i+1).bit(j),call);
                    code.add(decoder(low,high,call));
                }
                next.add(new Word(type,code));
            }
            rows=next;
        }
        var result=rows.getFirst();
        roms.add(new Rom(table.name(),table.span(),index.bits(),result.bits(),words));
        return result;
    }

    private int anyHigh(Word index,int lo,int hi,Ast.Node where) {
        if (hi-lo==1) return index.bit(lo);
        int mid=lo+(hi-lo)/2;
        return or(anyHigh(index,lo,mid,where),anyHigh(index,mid,hi,where),where);
    }

    private Word choose(int control,Word hi,Word lo,Ast.Node where) {
        var selected=new ArrayList<Integer>();
        for (int bit=0;bit<lo.type.bits;bit++) {
            int t=hi.bit(bit), f=lo.bit(bit);
            int result;
            if (unresolved.get(control) || unresolved.get(t) || unresolved.get(f)) result=select(control,t,f,where);
            else if (control==0 || t==f) result=f;
            else if (control==1) result=t;
            else if (t==1 && f==0) result=control;
            else if (t==0 && f==1) result=not(control,where);
            else result=select(control,t,f,where);
            selected.add(result);
        }
        return new Word(lo.type,selected);
    }

    Word expr(Ast.Expr e,Width hint) {
        return switch(e) {
            case Ast.Name name -> {
                if(drivers.containsKey(name.name())) {
                    var t=width(ports.get(name.name()).type(),name);
                    yield readOutput(name.name(),target(name,t).indices,name);
                }
                var port=ports.get(name.name());
                if(port!=null && Set.of("Clock","Pulse").contains(port.type()))
                    throw error(name,"CLOCK_AS_DATA "+port.type()+" 不能作为普通逻辑载荷");
                if(values.containsKey(name.name())||defs.containsKey(name.name()))yield named(name.name(),name);
                yield constantWord(params.get(name.name()),hint,name);
            }
            case Ast.Tuple tuple -> {
                var fields=new ArrayList<Word>();
                for(int i=0;i<tuple.items().size();i++)fields.add(expr(tuple.items().get(i),Width.field(hint,i)));
                yield Word.tuple(fields);
            }
            case Ast.Literal l when l.kind().equals("bool") -> bool(Boolean.parseBoolean(l.text())?1:0);
            case Ast.Literal l when l.kind().equals("int") && l.unit().isEmpty() ->
                    number(((Values.IntLiteral)Values.literal(l)).value(),hint,l);
            case Ast.Unary u when u.op().equals("!") || u.op().equals("~") -> {
                var value=expr(u.value(),hint);
                if(u.op().equals("!"))value.single(u);
                else if(value.type.bool || value.type.bus || value.type.tuple())throw error(u,"LOGIC_TYPE ~ 需要位组");
                yield new Word(value.type,value.bits.stream().map(id->not(id,u)).toList());
            }
            case Ast.Conditional c -> {
                int test=expr(c.condition(),Width.BOOL).single(c.condition());
                Word[] sides=pair(c.ifTrue(),c.ifFalse(),hint);
                require(sides[1],sides[0].type,c);
                var result=new ArrayList<Integer>();
                for(int i=0;i<sides[0].type.bits;i++)result.add(select(test,sides[0].bit(i),sides[1].bit(i),c));
                yield new Word(sides[0].type,result);
            }
            case Ast.Index index when index.indices().size()==1 -> {
                Ast.Expr bit=index.indices().getFirst();
                if (index.target() instanceof Ast.Name n && stateTables.containsKey(n.name()))
                    yield named(row(n.name(),bit).name(),index);
                if(index.target() instanceof Ast.Name n && drivers.containsKey(n.name())) {
                    Width type=width(ports.get(n.name()).type(),n);
                    yield readOutput(n.name(),indices(type,bit,index),index);
                }
                Word value=expr(index.target(),null);
                if(value.type.tuple())yield value.field(constant(bit),bit);
                var positions=indices(value.type,bit,index);
                yield new Word(new Width(positions.size(),false),positions.stream().map(value::bit).toList());
            }
            case Ast.Cast c -> convert(expr(c.value(),null),c.type(),c);
            case Ast.Call c when c.callee() instanceof Ast.Name n && n.name().equals("readWord") -> readWord(c);
            case Ast.Call c when c.callee() instanceof Ast.Name n && Set.of("Bit","Bool").contains(n.name())
                    && c.args().size()==1 -> convert(expr(c.args().getFirst().value(),null),n.name(),c);
            case Ast.Call c when c.callee() instanceof Ast.Name n && n.name().equals("slice") && c.args().size()==3 ->
                    slice(expr(c.args().getFirst().value(),null),constant(c.args().get(1).value()),constant(c.args().get(2).value()),c);
            case Ast.Call c when c.callee() instanceof Ast.Name n && c.args().size()==2 &&
                    Set.of("addWide","addWrap","addSaturate","addCarry").contains(n.name()) ->
                    binary(n.name(),c.args().get(0).value(),c.args().get(1).value(),hint,c);
            case Ast.Binary b -> binary(b.op(),b.left(),b.right(),hint,b);
            default -> throw error(e,"LOGIC_OPERATOR 缺少该表达式的物理原语");
        };
    }

    private Word convert(Word value,String name,Ast.Node loc) {
        if(!Set.of("Bit","Bool").contains(name) && !name.startsWith("Bits<"))
            throw error(loc,"LOGIC_TYPE 不支持的线路转换 "+name);
        Width to=width(name,loc);
        Width from=value.type;
        if(from.tuple() || from.bus || to.bits<from.bits || from.bool && to.bits!=1)
            throw error(loc,"LOGIC_TYPE "+from+" 不能转换为 "+to+"，缩窄须显式切片");
        var bits=new ArrayList<>(value.bits);
        while(bits.size()<to.bits)bits.add(0);
        return new Word(to,bits);
    }

    private static Word slice(Word value,int lo,int hi,Ast.Node where) {
        if(value.type.tuple() || value.type.bool || lo<0 || lo>=hi || hi>value.type.bits)
            throw error(where,"LOGIC_INDEX "+value.type+"["+lo+"..<"+hi+"]");
        return new Word(new Width(hi-lo,false),value.bits.subList(lo,hi));
    }

    private Word binary(String op,Ast.Expr a,Ast.Expr b,Width hint,Ast.Node loc) {
        if(op.equals("<<")||op.equals(">>")) {
            Word x=expr(a,hint);
            int n=constant(b);
            if(n<0 || x.type.bool || x.type.bus || x.type.tuple() || n>=x.type.bits)
                throw error(loc,"LOGIC_SHIFT "+x.type+" 的移位量须是小于位宽的非负整数，实际 "+n);
            var bits=new ArrayList<Integer>();
            for(int i=0;i<x.type.bits;i++) {
                long source=op.equals("<<")?(long)i-n:(long)i+n;
                bits.add(source<0 || source>=x.type.bits?0:x.bit((int)source));
            }
            return new Word(x.type,bits);
        }
        boolean compare=Set.of("==","!=","<","<=",">",">=").contains(op);
        Word[] operands=pair(a,b,compare?null:hint);
        Word x=operands[0],y=operands[1];
        if(x.type.tuple() || y.type.tuple())throw error(loc,"LOGIC_TUPLE 运算前须先选取元组成员");
        if(x.type.bus || y.type.bus)throw error(loc,"PORT_MAPPING 总线须先显式选择有序通道");
        if(Set.of("&&","||").contains(op))throw error(loc,"LOGIC_OPERATOR 线路逻辑使用 & 或 |");
        if((compare || Set.of("&","|","^").contains(op)) && x.type.bits!=y.type.bits)
            throw error(loc,"LOGIC_WIDTH "+x.type+" "+op+" "+y.type+" 需要相同位宽");
        try { Values.binaryType(op,x.type.toString(),y.type.toString()); }
        catch(IllegalArgumentException ex) { throw error(loc,"LOGIC_TYPE "+x.type+" "+op+" "+y.type); }
        int w=Math.max(x.type.bits,y.type.bits);
        if(compare) {
            int equal=1,less=0;
            for(int i=w-1;i>=0;i--) {
                if(!op.equals("==")&&!op.equals("!="))
                    less=or(less,and(equal,and(not(x.bit(i),loc),y.bit(i),loc),loc),loc);
                equal=and(equal,not(xor(x.bit(i),y.bit(i),loc),loc),loc);
            }
            return bool(switch(op) {
                case "==" -> equal;
                case "!=" -> not(equal,loc);
                case "<" -> less;
                case "<=" -> or(less,equal,loc);
                case ">" -> not(or(less,equal,loc),loc);
                default -> not(less,loc);
            });
        }
        if(Set.of("&","|","^").contains(op)) {
            var result=new ArrayList<Integer>();
            for(int i=0;i<w;i++)result.add(switch(op) {
                case "&" -> and(x.bit(i),y.bit(i),loc);
                case "|" -> or(x.bit(i),y.bit(i),loc);
                default -> xor(x.bit(i),y.bit(i),loc);
            });
            return new Word(new Width(w,x.type.bool),result);
        }
        if(x.type.bool)throw error(loc,"LOGIC_TYPE "+op+" 需要无符号位向量");
        if(op.equals("*")) {
            int n=x.type.bits+y.type.bits;
            Word product=number(BigInteger.ZERO,new Width(n,false),loc);
            for(int j=0;j<y.type.bits;j++) {
                var terms=new ArrayList<Integer>(Collections.nCopies(n,0));
                for(int i=0;i<x.type.bits;i++)terms.set(i+j,and(x.bit(i),y.bit(j),loc));
                product=add(product,new Word(product.type,terms),"addWrap",n,loc);
            }
            return product;
        }
        if(!Set.of("+","addWide","addWrap","addSaturate","addCarry").contains(op))
            throw error(loc,"LOGIC_OPERATOR "+op);
        if(op.equals("addCarry")) {
            Word wide=add(x,y,"addWide",w,loc);
            return Word.tuple(List.of(slice(wide,0,w,loc),slice(wide,w,w+1,loc)));
        }
        return add(x,y,op,w,loc);
    }

    private Word add(Word a,Word b,String op,int width,Ast.Node loc) {
        var bits=new ArrayList<Integer>();
        int carry=0;
        for(int i=0;i<width;i++) {
            int x=a.extended(i),y=b.extended(i);
            int half=xor(x,y,loc);
            bits.add(xor(half,carry,loc));
            if(!op.equals("addWrap") || i+1<width)
                carry=nand(nand(x,y,loc),nand(half,carry,loc),loc);
        }
        if(op.equals("addWide")||op.equals("+"))bits.add(carry);
        if(op.equals("addSaturate"))for(int i=0;i<width;i++)bits.set(i,or(bits.get(i),carry,loc));
        return new Word(new Width(bits.size(),false),bits);
    }
}
