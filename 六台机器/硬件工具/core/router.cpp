// 块级红石布局布线。直线与台阶均走一格，每段信号经一只隔离中继器。
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <limits>
#include <numeric>
#include <queue>
#include <random>
#include <stdexcept>
#include <string>
#include <tuple>
#include <unordered_set>
#include <utility>
#include <vector>
using namespace std;

struct XYZ {int x,y,z;};
int X,Y,Z,area,volume,N;
int dir[4];
mt19937 rng(241);
int pick(int n) {return rng() % n;}
double uniform() {return double(rng()) / 4294967296.;}
int grid(int x,int y,int z) {return x+X*z+area*y;}
vector<XYZ> xyz;
struct Cell {
    string kind;
    int p=-1, outdir=0;
    vector<int> ins, pins;
    vector<pair<int,int>> fan;
    vector<pair<int,double>> adj;
    double wt=1;
    bool pad=false;
    int out() const {return pad?p:p+dir[outdir];}
    int in(int j) const {return pad?p:p+dir[pins[j]];}
};
vector<Cell> nodes;

int distance3(int a,int b) {
    auto [x,y,z]=xyz[a]; auto [u,v,w]=xyz[b];
    return max(abs(y-v),abs(x-u)+abs(z-w));
}
double length3(int a,int b) {
    auto [x,y,z]=xyz[a]; auto [u,v,w]=xyz[b];
    auto h=abs(x-u)+abs(z-w), d=abs(y-v);
    auto r=max(h,d);
    return r+0.20*(h+d)+0.011*r*r;
}
void read(istream &f) {
    f>>X>>Y>>Z>>N;
    if(!f || min({X,Y,Z})<3) throw runtime_error("grid");
    area=X*Z; volume=area*Y;
    dir[0]=1;dir[1]=X;dir[2]=-1;dir[3]=-X;
    for(int p=0;p<volume;p++)xyz.push_back({p%X,p/area,p/X%Z});
    nodes.resize(N);
    for(int i=0;i<N;i++){
        auto &c=nodes[i];int x,y,z,n;
        f>>c.kind>>x>>y>>z>>n;
        if(!f || n>3) throw runtime_error("node");
        if(x>=0){
            if(x>=X||y<0||y>=Y||z<0||z>=Z)throw runtime_error("pad range");
            c.p=grid(x,y,z);c.pad=true;
        }
        c.ins.resize(n); c.pins.resize(n,0);
        for(int j=0;j<n;++j){
            int a;f>>a;c.ins[j]=a;
            nodes.at(a).fan.push_back({i,j});
        }
    }
    for(int i=0;i<N;i++){
        auto &c=nodes[i];
        c.wt=pow(2./max<size_t>(2,c.fan.size()),0.74);
        for(auto [k,p]:c.fan){
            double w=c.wt;
            if(c.kind=="LATCH" && nodes[k].kind=="LATCH" && !p)w*=2.;
            c.adj.push_back({k,w});
            nodes[k].adj.push_back({i,w});
        }
    }
}
double energy(int i){
    if(i<0)return 0;
    auto &c=nodes[i];double sum=0;
    for(auto [t,w]:c.adj)sum+=length3(c.p,nodes[t].p)*w;
    return sum;
}
void place(int py, int effort){
    vector<int> slots, order;
    for(int y=1;y+1<Y;y+=py)
        for(int z=2;z+2<Z;z+=3)
            for(int x=2;x+2<X;x+=3)slots.push_back(grid(x,y,z));
    for(int i=0;i<N;i++)if(!nodes[i].pad)order.push_back(i);
    if(slots.size()<order.size()) throw runtime_error("not enough gate slots");
    cerr<<order.size()<<" gates, "<<slots.size()<<" sites, "<<volume<<" lattice nodes\n";
    int nx=1+(X-5)/3, nz=1+(Z-5)/3, ny=1+(Y-3)/py;
    if(nx*nz*ny!=(int)slots.size()) throw runtime_error("sites");
    shuffle(order.begin(),order.end(),rng);
    order.resize(slots.size(),-1);
    shuffle(order.begin(),order.end(),rng);
    for(size_t i=0;i<slots.size();i++)if(order[i]>=0)nodes[order[i]].p=slots[i];
    int width=max({nx,ny,nz});
    for(int stage=0;stage<72;stage++){
        double f=stage/71., temp=22.*pow(.0025,f);
        int radius=max(1,(int)round(width*pow(1./width,f)));
        for(int it=0;it<N*effort;it++){
            int a=pick(slots.size()), b;
            if(stage<12 || pick(30)==0)b=pick(slots.size());
            else{
                int i=a%nx,j=a/nx%nz,k=a/(nx*nz);
                auto move=[&](int x,int s){
                    int lo=max(0,x-radius);return lo+pick(min(s,x+radius+1)-lo);
                };
                b=move(i,nx)+nx*(move(j,nz)+nz*move(k,ny));
            }
            int i=order[a],j=order[b];if(i==j)continue;
            double old=energy(i)+energy(j);
            if(i>=0)nodes[i].p=slots[b];
            if(j>=0)nodes[j].p=slots[a];
            double diff=energy(i)+energy(j)-old;
            if(diff<=0 || uniform()<exp(-diff/temp))swap(order[a],order[b]);
            else {
                if(i>=0)nodes[i].p=slots[a];
                if(j>=0)nodes[j].p=slots[b];
            }
        }
    }
    // 主输入正对后端。比较器和锁的控制线可以从两侧任选一侧接入。
    for(int pass=0;pass<4;pass++){
        shuffle(order.begin(),order.end(),rng);
        for(int i:order){
            if(i<0)continue;
            auto &c=nodes[i];
            double best=1e100;int bd=0; vector<int> bp;
            for(int d=0;d<4;d++){
                auto p=c.p+dir[d];double eo=0;
                for(auto [t,j]:c.fan)eo+=length3(p,nodes[t].in(j))*c.wt;
                vector<int> opts;
                for(int a=0;a<4;a++)if(a!=d)opts.push_back(a);
                do{
                    if((c.kind=="LATCH"||c.kind=="MASK")&&opts[0]!=(d^2))continue;
                    double e=eo;
                    for(size_t k=0;k<c.ins.size();k++){
                        auto &src=nodes[c.ins[k]];
                        e+=length3(src.out(),c.p+dir[opts[k]])*src.wt;
                    }
                    if(e<best){best=e;bd=d;bp=opts;}
                }while(next_permutation(opts.begin(),opts.end()));
            }
            c.outdir=bd;
            copy_n(bp.begin(),c.ins.size(),c.pins.begin());
        }
    }
}

struct Line {
    int root;
    vector<int> targets;
    vector<pair<int,int>> edges;
    vector<int> used;
    vector<pair<int,int>> ends;
};
vector<Line> lines;
struct Resource {int used=0, mark=-1; float penalty=0; bool fixed=false;};
vector<Resource> pool;
struct Edge {int to,r1,r2;};
struct State {
    float cost;
    int step,parent,seen=-1,closed=-1;
    array<Edge,12> next;
    int n=0;
};
vector<State> states;
pair<int,int> track(int a,int b) {
    int ax=a%area,bx=b%area, t=min(ax,bx)+volume*(abs(ax-bx)==1?1:2);
    return {t+a/area*area,t+b/area*area};
}
void prepare(){
    pool.resize(volume*3);
    lines.resize(N);states.resize(volume);
    auto fix=[&](int p) {
        if(pool.at(p).fixed)throw runtime_error("overlapping pins");
        pool[p].fixed=true;
    };
    for(int i=0;i<N;i++){
        auto &c=nodes[i];auto &l=lines[i];l.root=c.out();fix(c.p);
        if(!c.pad){
            fix(l.root);pool[track(c.p,l.root).first].fixed=true;
            l.ends.push_back({c.p,l.root});
        }
        for(auto [t,j]:c.fan){
            auto &sink=nodes[t];int p=sink.in(j);
            if(!sink.pad){
                fix(p);pool[track(p,sink.p).first].fixed=true;
                l.ends.push_back({p,sink.p});
            }
            l.targets.push_back(p);
        }
        stable_sort(l.targets.begin(),l.targets.end(),[&](int a,int b){return distance3(l.root,a)<distance3(l.root,b);});
    }
    for(int a=0;a<volume;a++){
        auto [x,y,z]=xyz[a];
        for(int d=0;d<4;d++){
            if((d==0&&x+1==X)||(d==1&&z+1==Z)||(d==2&&!x)||(d==3&&!z))continue;
            for(int j:{0,1,-1}){
                if(y+j<0||y+j>=Y)continue;
                int b=a+dir[d]+area*j;
                auto [r1,r2]=track(a,b);
                if(pool[r1].fixed||pool[r2].fixed)continue;
                states[a].next[states[a].n++]={b,r1,r2};
            }
        }
    }
}

struct Entry {
    float rank,cost; int p;
    bool operator<(const Entry &o)const{
        if(rank==o.rank)return cost<o.cost;
        return rank>o.rank;
    }
};
int stamp=0, generation=0;
long long visits=0;
float pressure=0;
float bill(int resource){
    auto &r=pool[resource];
    return r.penalty+pressure*r.used;
}

void route(int i){
    Line &line=lines[i];
    for(int r:line.used)pool[r].used--;
    line.edges.clear();line.used.clear();
    ++generation;
    vector<int> tree{line.root};states[line.root].step=0;pool[line.root].mark=generation;
    for(int goal:line.targets){
        int tries=0;
        vector<int> excluded;
        for(;;){
            ++stamp;
            priority_queue<Entry> pq;
            for(int p:tree){
                auto &s=states[p];
                s.cost=s.step*0.32f;s.parent=-1;s.seen=stamp;
                pq.push({s.cost+1.25f*distance3(p,goal),s.cost,p});
            }
            while(!pq.empty()){
                auto [bound,cost,p]=pq.top();pq.pop();
                State &s=states[p];
                if(s.closed==stamp||s.cost<cost)continue;
                s.closed=stamp;visits++;
                if(p==goal)break;
                for(int k=0;k<s.n;k++){
                    auto [b,r1,r2]=s.next[k];
                    auto &t=states[b];
                    if(t.closed==stamp || pool[b].mark==generation || (pool[b].fixed&&b!=goal))continue;
                    if(pool[r1].mark==generation||pool[r2].mark==generation)continue;
                    if(s.parent!=-1 && s.parent%area==b%area)continue;
                    if(b%area==goal%area && b!=goal) continue;
                    float val=cost+1.f+bill(b)+bill(r1);
                    if(r2!=r1)val+=bill(r2)+0.145f;
                    if(t.seen==stamp && t.cost<=val)continue;
                    t.seen=stamp;t.cost=val;t.parent=p;
                    pq.push({val+1.25f*distance3(b,goal),val,b});
                }
            }
            if(states[goal].closed!=stamp){
                auto [x,y,z]=xyz[goal];
                cerr<<"target "<<x<<","<<y<<","<<z<<" tried "<<tries<<" tree size "<<tree.size()<<"\n";
                for(int k=0;k<states[goal].n;k++){
                    auto [b,r1,r2]=states[goal].next[k];
                    cerr<<b<<" fixed="<<pool[b].fixed<<" reached="<<(states[b].closed==stamp)<<" used="<<(pool[r1].mark==generation || pool[r2].mark==generation)<<"\n";
                }
                throw runtime_error("unreachable pin on net "+to_string(i));
            }
            vector<pair<int,int>> path;
            unordered_set<int> checks;
            int conflict=-1;
            for(int b=goal;states[b].parent!=-1;b=states[b].parent){
                int a=states[b].parent;
                path.push_back({a,b});
                auto [r1,r2]=track(a,b);
                if(!checks.insert(r1).second || (r1!=r2 && !checks.insert(r2).second))conflict=r1;
            }
            if(conflict>=0){
                if(++tries>12) throw runtime_error("diagonal overlap");
                pool[conflict].mark=generation;excluded.push_back(conflict);
                continue;
            }
            for(int r:excluded)pool[r].mark=-1;
            reverse(path.begin(),path.end());
            auto use=[&](int r){
                pool[r].mark=generation;
                if(!pool[r].fixed){line.used.push_back(r);pool[r].used++;}
            };
            for(auto [a,b]:path){
                line.edges.push_back({a,b});tree.push_back(b);
                states[b].step=states[a].step+1;
                use(b);auto [r1,r2]=track(a,b);
                use(r1);if(r1!=r2)use(r2);
            }
            break;
        }
    }
}

void wire(){
    vector<int> order;
    for(int i=0;i<N;i++)if(!lines[i].targets.empty())order.push_back(i);
    shuffle(order.begin(),order.end(),rng);
    stable_sort(order.begin(),order.end(),[](int a,int b){return lines[a].targets.size()>lines[b].targets.size();});
    for(int pass=0;pass<120;pass++){
        visits=0;pressure=min(15.f,1.8f*powf(1.17f,pass));
        int moved=0, count=0;
        for(int i:order){
            auto &l=lines[i];bool change=pass==0;
            if(!change)for(int r:l.used)if(pool[r].used>1){change=true;break;}
            if(change){route(i);moved++;}
            count+=l.edges.size()+l.ends.size();
        }
        int conflict=0;
        for(auto &r:pool)if(r.used>1){
            conflict+=r.used-1;r.penalty+=(r.used-1)*1.25f;
        }
        cerr<<"pass "<<pass<<" nets "<<moved<<" hops "<<count<<" visits "<<visits<<" collisions "<<conflict<<"\n";
        if(!conflict)return;
        if(pass==119) for(int r=0;r<(int)pool.size();r++)if(pool[r].used>1){
            auto v=xyz[r%volume];cerr<<"obstruction "<<v.x<<","<<v.y<<","<<v.z<<" layer "<<r/volume<<" by";
            for(int i:order)for(int p:lines[i].used)if(p==r)cerr<<" "<<i;
            cerr<<"\n";
        }
        shuffle(order.begin(),order.end(),rng);
    }
    throw runtime_error("unrouted nets");
}
void writeout(ostream &f){
    f<<X<<" "<<Y<<" "<<Z<<" "<<N<<"\n";
    for(int i=0;i<N;i++){
        auto &c=nodes[i];auto &l=lines[i];
        f<<i<<" "<<c.p<<" "<<c.outdir<<" "<<c.pins.size();
        for(auto j:c.pins)f<<" "<<j;
        f<<" "<<l.ends.size()+l.edges.size();
        for(auto [a,b]:l.ends)f<<" "<<a<<" "<<b;
        for(auto [a,b]:l.edges)f<<" "<<a<<" "<<b;
        f<<"\n";
    }
}
int main(int argc,char **argv)try{
    if(argc<3)throw runtime_error("router grid.net grid.map [seed] [layerPitch] [effort]");
    ifstream spec(argv[1]);
    if(argc>3)rng.seed(stoi(argv[3]));
    read(spec);
    place(argc>4?stoi(argv[4]):3,argc>5?stoi(argv[5]):26);
    prepare();wire();
    ofstream f(argv[2]);writeout(f);
    return f?0:1;
}catch(const exception &e){cerr<<e.what()<<"\n";return 1;}
