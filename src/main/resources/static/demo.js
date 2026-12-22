'use strict';
const $ = id => document.getElementById(id);
const text = (id,value) => { $(id).textContent = value; };
const statuses = ['PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED'];
const sleep = ms => new Promise(resolve => setTimeout(resolve,ms));
const short = id => id ? id.slice(0,8) : '—';
const readable = value => String(value || '').replaceAll('_',' ');
const terminal = status => ['DELIVERED','CANCELLED'].includes(status);
let state = { enabled:false, actors:null, order:null, snapshot:null, offers:[], busy:false,
  center:{lat:18.5204,lng:73.8567}, drop:{lat:18.5324,lng:73.8747}, positions:new Map(), pinging:false, polling:false, stream:null, session:0 };
let map, pickupMarker, dropMarker, riderMarker, line, lastMapSession=-1;

function notice(message,kind='') {
  $('notice').className='notice '+kind;
  $('notice').querySelector('span').textContent=message;
}
function log(message,kind='') {
  const container=$('activity'); container.querySelector('.empty')?.remove();
  const row=document.createElement('div'); row.className='activity-row '+kind;
  const time=document.createElement('time'); time.textContent=new Date().toLocaleTimeString('en-IN',{hour12:false});
  const span=document.createElement('span'); span.textContent=message;
  row.append(time,span); container.prepend(row);
  while(container.children.length>90)container.lastElementChild.remove();
}
async function api(path,{method='GET',actor,body,headers={},signal}={}) {
  const h={Accept:'application/json',...headers};
  if(actor)h.Authorization='Bearer '+actor.token;
  if(body!==undefined)h['Content-Type']='application/json';
  const res=await fetch(path,{method,headers:h,body:body===undefined?undefined:JSON.stringify(body),signal,cache:'no-store'});
  const raw=await res.text(); let data;
  try{data=JSON.parse(raw)}catch{data={}}
  if(!res.ok)throw new Error(data.error?.message || data.message || 'HTTP '+res.status);
  return data;
}
const customer=()=>state.actors?.customers[0];
const restaurant=()=>state.actors?.restaurants[0];
const assigned=()=>state.actors?.riders.find(r=>r.id===state.order?.rider_id);
function updateOrder(order) {
  if(!order?.id)return;
  if(state.order?.id===order.id && Number(order.updated_at || 0)<Number(state.order.updated_at || 0))return;
  const prior=state.order?.status;
  state.order=order;
  if(prior!==order.status)log('Order '+short(order.id)+' · '+readable(order.status),'good');
  if(terminal(order.status))state.offers=[];
  render();
}
function applyTracking(data) {
  if(!state.order || data.order_id!==state.order.id || Number(data.updated_at||0)<Number(state.order.updated_at||0))return;
  const previous=state.snapshot;
  state.snapshot=data;
  state.order={...state.order,status:data.status,rider_id:data.rider_id,paid:data.paid,updated_at:data.updated_at};
  if(!previous || previous.status!==data.status || previous.rider_id!==data.rider_id)log('Tracking · '+readable(data.status)+(data.rider_id?' · rider '+short(data.rider_id):''),'good');
  if(data.location && (!previous?.location || previous.location.seen_at!==data.location.seen_at))log('SSE rider location · '+Number(data.location.lat).toFixed(5)+', '+Number(data.location.lng).toFixed(5));
  if(data.location)state.lastLocation=data.location;
  if(terminal(data.status))state.offers=[];
  render();
}
function streamStatus(name,note) {
  text('stream-status',name);text('stream-note',note);
}
function disconnect() {
  const controller=state.stream; state.stream=null;controller?.abort();
  streamStatus('Disconnected','Server-sent events');
}
async function track(orderId,actor) {
  disconnect();
  const controller=new AbortController();state.stream=controller;
  while(!controller.signal.aborted && state.order?.id===orderId){
    try{
      streamStatus('Connecting','Authenticated SSE');
      const response=await fetch('/api/orders/'+orderId+'/track',{headers:{Authorization:'Bearer '+actor.token,Accept:'text/event-stream'},signal:controller.signal,cache:'no-store'});
      if(!response.ok || !response.body)throw new Error('Tracking HTTP '+response.status);
      streamStatus('Live','Receiving SSE snapshots');
      const reader=response.body.getReader();const decoder=new TextDecoder();let buffer='';
      try{
        while(!controller.signal.aborted){
          const {value,done}=await reader.read();if(done)break;
          buffer+=decoder.decode(value,{stream:true});let match;
          while((match=/\r?\n\r?\n/.exec(buffer))){
            const frame=buffer.slice(0,match.index);buffer=buffer.slice(match.index+match[0].length);
            const body=frame.split(/\r?\n/).filter(l=>l.startsWith('data:')).map(l=>l.slice(5).trimStart()).join('\n');
            if(body){try{applyTracking(JSON.parse(body));}catch(e){console.warn('Invalid tracking event',e)}}
          }
          if(buffer.length>1000000)throw new Error('Invalid event stream');
          if(terminal(state.order?.status) && state.snapshot?.status===state.order.status){
            streamStatus('Complete','Final order snapshot received');await reader.cancel();return;
          }
        }
      }finally{reader.releaseLock()}
    }catch(e){if(controller.signal.aborted)return;log('Tracking reconnect: '+e.message,'error')}
    if(controller.signal.aborted || state.order?.id!==orderId)return;
    streamStatus('Reconnecting','Retry in 2 seconds'); await sleep(2000);
  }
}
function markerIcon(label,cls) {
  return L.divIcon({className:'marker-live',html:'<div class="leaflet-pill '+cls+'">'+label+'</div>',iconSize:[34,34],iconAnchor:[17,17]});
}
function initMap(){
  if(!window.L){$('map-fallback').style.display='block';return}
  try{
    map=L.map('map',{scrollWheelZoom:false}).setView([state.center.lat,state.center.lng],13);
    const tiles=L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>'}).addTo(map);
    let loaded=false;
    tiles.on('tileload',()=>{loaded=true;$('map-fallback').style.display='none'});
    setTimeout(()=>{if(!loaded)$('map-fallback').style.display='block'},6000);
    pickupMarker=L.marker([state.center.lat,state.center.lng],{icon:markerIcon('P','shop')}).addTo(map).bindTooltip('Restaurant');
    dropMarker=L.marker([state.drop.lat,state.drop.lng],{icon:markerIcon('D','home')}).addTo(map).bindTooltip('Delivery destination');
    line=L.polyline([], {color:'#e16a52',weight:3,dashArray:'7 9',opacity:.8}).addTo(map);
  }catch(e){map=null;$('map-fallback').style.display='block'}
}
function renderMap(){
  const o=state.order;
  const p=o?{lat:o.pickup_lat,lng:o.pickup_lng}:state.center;
  const d=o?{lat:o.drop_lat,lng:o.drop_lng}:state.drop;
  const r=state.lastLocation;
  if(map){
    pickupMarker.setLatLng([p.lat,p.lng]);dropMarker.setLatLng([d.lat,d.lng]);
    if(r){
      if(!riderMarker)riderMarker=L.marker([r.lat,r.lng],{icon:markerIcon('R','rider')}).addTo(map).bindTooltip('Assigned rider');
      else riderMarker.setLatLng([r.lat,r.lng]);
    }else if(riderMarker){riderMarker.remove();riderMarker=null}
    line.setLatLngs(r && o?.status==='PICKED_UP'?[[r.lat,r.lng],[d.lat,d.lng]]:[[p.lat,p.lng],[d.lat,d.lng]]);
    if(lastMapSession!==state.session){map.fitBounds([[p.lat,p.lng],[d.lat,d.lng]],{padding:[48,48],maxZoom:14});lastMapSession=state.session}
  }
  const minLat=Math.min(p.lat,d.lat,r?.lat??p.lat)-.003,maxLat=Math.max(p.lat,d.lat,r?.lat??p.lat)+.003;
  const minLng=Math.min(p.lng,d.lng,r?.lng??p.lng)-.004,maxLng=Math.max(p.lng,d.lng,r?.lng??p.lng)+.004;
  function place(id,v){$(id).style.left=100*(v.lng-minLng)/(maxLng-minLng)+'%';$(id).style.top=100*(maxLat-v.lat)/(maxLat-minLat)+'%'}
  place('point-pickup',p);place('point-drop',d);
  $('point-rider').hidden=!r;if(r)place('point-rider',r);
}
function renderOffers(){
  const el=$('offer-list');el.replaceChildren();
  text('offer-count',state.offers.length);
  if(!state.offers.length){
    const p=document.createElement('p');p.className='empty';
    p.textContent=state.order?.rider_id?'Rider assigned successfully.':state.order?.status==='READY'?'Waiting for an offer from the dispatch worker…':'Offers appear after the order becomes READY.';
    el.append(p);return;
  }
  for(const item of state.offers){
    const row=document.createElement('div');row.className='offer';
    const meta=document.createElement('div'), name=document.createElement('strong'),detail=document.createElement('small'),btn=document.createElement('button');
    name.textContent='Rider '+short(item.rider.id);detail.textContent='Offer '+short(item.offer_id);
    meta.append(name,detail);btn.className='button primary';btn.textContent='Accept offer';btn.disabled=state.busy;
    btn.onclick=()=>run(()=>acceptOffer(item));row.append(meta,btn);el.append(row);
  }
}
function render(){
  const o=state.order,s=state.snapshot,r=state.lastLocation;
  const status=o?.status, ended=terminal(status);
  text('actor-badge',state.actors?'3 test riders':'No session');
  text('order-status',status?readable(status):'No order');text('order-id',o?'ID '+short(o.id):'Create a test order to begin');
  $('order-id').title=o?.id||'';
  text('payment-status',o?(o.paid?'Verified':'Pending'):'—');
  text('payment-note',o?.paid?'Signed mock payment processed':'Signed mock webhook');
  const eta=status==='DELIVERED'?0:s?.eta_seconds;
  text('eta',eta===0?'Delivered':Number.isFinite(eta)?Math.ceil(eta/60)+' min':'—');
  text('eta-note',eta===0?'Final delivery recorded':Number.isFinite(eta)?'Approximate backend ETA':'Available after rider assignment');
  text('rider-badge',o?.rider_id?(ended?'Assigned · final':s?.rider_online?'Online':'Assigned'):'Unassigned');
  text('rider-id',o?.rider_id||'—');
  text('rider-coordinate',r?Number(r.lat).toFixed(5)+', '+Number(r.lng).toFixed(5):'—');
  text('ping-note',ended?'Test location pings stopped.':state.actors?'Test rider pings every 5 seconds.':'Location pings follow the test session.');
  const current=statuses.indexOf(status);
  for(const li of $('lifecycle').children){
    const i=statuses.indexOf(li.dataset.step);
    li.classList.toggle('completed',i<current || status==='DELIVERED'&&i===current);
    li.classList.toggle('current',i===current && status!=='DELIVERED');
  }
  const block=state.busy||!state.enabled;
  const allowed={session:!o||ended,auto:!o||ended,create:state.actors&&(!o||ended),pay:status==='PLACED'&&!o.paid,accept:status==='PLACED'&&o.paid,ready:status==='ACCEPTED',pickup:status==='READY'&&assigned(),deliver:status==='PICKED_UP'&&assigned(),cancel:['PLACED','ACCEPTED','READY'].includes(status),move:!ended&&assigned(),ask:!!o};
  for(const [id,allowedNow] of Object.entries(allowed))$(id).disabled=block||!allowedNow;
  document.querySelectorAll('.chip').forEach(b=>b.disabled=block||!o);
  renderOffers();renderMap();
}
async function run(action){
  if(state.busy)return;
  state.busy=true;render();
  try{await action();notice('Test workspace ready. All actions use the live backend.','good')}
  catch(e){notice(e.message,'bad');log(e.message,'error')}
  finally{state.busy=false;render()}
}
async function newSession(){
  disconnect();state.session++;state.actors=null;state.order=null;state.snapshot=null;state.lastLocation=null;state.offers=[];state.positions=new Map();
  state.center={lat:18.5204+(Math.random()-.5)*.06,lng:73.8567+(Math.random()-.5)*.06};
  state.drop={lat:state.center.lat+.012,lng:state.center.lng+.018};
  $('answer').textContent='Ask a question after placing an order.';text('support-mode','Order tools');render();
  notice('Creating isolated test actors…');
  state.actors=await api('/api/eval/actors',{method:'POST',body:{riders:3,restaurants:1,customers:1,near:state.center,rider_capacity:2}});
  state.actors.riders.forEach((r,i)=>state.positions.set(r.id,{lat:state.center.lat+i*.00001,lng:state.center.lng}));
  log('Created 1 customer, 1 restaurant, 3 test riders','good');render();
}
async function createOrder(){
  const amount=Number($('amount').value);
  if(!Number.isFinite(amount)||amount<1||amount>100000)throw new Error('Enter an order total between ₹1 and ₹100,000.');
  disconnect();state.order=null;state.snapshot=null;state.lastLocation=null;state.offers=[];render();
  const key=globalThis.crypto?.randomUUID?.()||Date.now()+'-'+Math.random().toString(36).slice(2);
  const order=await api('/api/orders',{method:'POST',actor:customer(),headers:{'Idempotency-Key':key},body:{restaurant_id:restaurant().id,total:Math.round(amount*100)/100,dropoff:state.drop}});
  updateOrder(order);void track(order.id,customer());
}
async function refreshOrder(){
  if(!state.order)return;
  const id=state.order.id;const order=await api('/api/orders/'+id,{actor:customer()});
  if(state.order?.id===id)updateOrder(order);
}
async function pay(){
  await api('/api/eval/orders/'+state.order.id+'/mock-payment',{method:'POST',actor:customer()});
  log('Mock payment verified by signed webhook handler','good');await refreshOrder();
}
async function transition(status,actor){
  const data=await api('/api/orders/'+state.order.id+'/status',{method:'POST',actor,body:{status}});
  updateOrder(data);
}
async function pollOffers(){
  if(state.polling||!state.actors||state.order?.status!=='READY'||state.order.rider_id)return;
  state.polling=true;const id=state.order.id,session=state.session;
  try{
    const results=await Promise.all(state.actors.riders.map(async rider=>{
      const response=await api('/api/riders/'+rider.id+'/offers',{actor:rider});
      return response.offers.filter(o=>o.order_id===id).map(o=>({...o,rider}));
    }));
    if(state.session===session&&state.order?.id===id&&!state.order.rider_id&&state.order.status==='READY'){
      const offers=results.flat();
      if(offers.some(o=>!state.offers.some(p=>p.offer_id===o.offer_id)))log('Dispatch worker returned a rider offer','good');
      state.offers=offers;render();
    }
  }finally{state.polling=false}
}
async function acceptOffer(item){
  await api('/api/riders/'+item.rider.id+'/offers/'+item.offer_id+'/accept',{method:'POST',actor:item.rider});
  state.offers=[];log('Rider '+short(item.rider.id)+' accepted the offer','good');await refreshOrder();
}
async function ping(rider,point){
  const out=await api('/api/riders/'+rider.id+'/location',{method:'POST',actor:rider,body:point});
  state.positions.set(rider.id,{lat:out.lat,lng:out.lng});
}
async function pingAll(){
  if(state.pinging||state.busy||!state.actors||terminal(state.order?.status))return;
  state.pinging=true;
  try{await Promise.all(state.actors.riders.map(r=>ping(r,state.positions.get(r.id))))}
  catch(e){log('Location ping: '+e.message,'error')}
  finally{state.pinging=false}
}
async function move(fraction=.3){
  const r=assigned();if(!r)throw new Error('Assigned rider is not part of this test session.');
  const current=state.positions.get(r.id),o=state.order;
  const dest=o.status==='PICKED_UP'?{lat:o.drop_lat,lng:o.drop_lng}:{lat:o.pickup_lat,lng:o.pickup_lng};
  const p={lat:current.lat+(dest.lat-current.lat)*fraction,lng:current.lng+(dest.lng-current.lng)*fraction};
  await ping(r,p);log('Location API accepted '+p.lat.toFixed(5)+', '+p.lng.toFixed(5),'good');
}
async function ask(question){
  if(!question.trim())throw new Error('Enter a support question.');
  const result=await api('/api/support/ask',{method:'POST',actor:customer(),body:{order_id:state.order.id,question:question.trim()}});
  const p=document.createElement('p');p.textContent=result.answer;
  const reason=document.createElement('span');reason.className='answer-reason';
  reason.textContent='Delay classification: '+readable(result.delay_reason);
  $('answer').replaceChildren(p,reason);text('support-mode',result.mode==='model_tool_call'?'Model tool call':'Grounded tools');
  log('Support tools: '+(result.tool_calls||[]).map(t=>t.name).join(', '),'good');
}
async function auto(){
  await newSession();await createOrder();await pay();
  await transition('ACCEPTED',restaurant());await sleep(700);
  await transition('READY',restaurant());
  notice('Waiting for the asynchronous dispatch worker…');
  const end=Date.now()+60000;let nextPing=0;
  while(Date.now()<end && !state.order.rider_id){
    if(Date.now()>=nextPing){await Promise.all(state.actors.riders.map(r=>ping(r,state.positions.get(r.id))));nextPing=Date.now()+5000}
    await pollOffers();
    if(state.offers.length){await acceptOffer(state.offers[0]);break}
    await sleep(1100);
  }
  if(!assigned())throw new Error('No test rider accepted within 60 seconds. Use the manual controls or cancel the test order.');
  await move(1);await sleep(1100);
  await transition('PICKED_UP',assigned());
  const r=assigned(),o=state.order;
  for(let i=1;i<=5;i++){
    await sleep(1500);
    const t=i/5;
    await ping(r,{lat:o.pickup_lat+(o.drop_lat-o.pickup_lat)*t,lng:o.pickup_lng+(o.drop_lng-o.pickup_lng)*t});
  }
  await sleep(1200);await transition('DELIVERED',r);
  await ask('Where is my order?');log('End-to-end API demo completed','good');
}
$('session').onclick=()=>run(newSession);
$('auto').onclick=()=>run(auto);
$('create').onclick=()=>run(createOrder);
$('pay').onclick=()=>run(pay);
$('accept').onclick=()=>run(()=>transition('ACCEPTED',restaurant()));
$('ready').onclick=()=>run(()=>transition('READY',restaurant()));
$('pickup').onclick=()=>run(()=>transition('PICKED_UP',assigned()));
$('deliver').onclick=()=>run(()=>transition('DELIVERED',assigned()));
$('cancel').onclick=()=>run(()=>transition('CANCELLED',customer()));
$('move').onclick=()=>run(()=>move());
$('clear-log').onclick=()=>{$('activity').replaceChildren();const p=document.createElement('p');p.className='empty';p.textContent='No events yet.';$('activity').append(p)};
$('ask-form').onsubmit=e=>{e.preventDefault();void run(()=>ask($('question').value))};
document.querySelectorAll('.chip').forEach(b=>b.onclick=()=>{$('question').value=b.dataset.question;void run(()=>ask(b.dataset.question))});
window.addEventListener('pagehide',disconnect);
setInterval(()=>{if(!state.busy)void pollOffers().catch(e=>log('Offers: '+e.message,'error'))},1800);
setInterval(()=>void pingAll(),5000);
async function boot(){
  initMap();render();
  try{
    const [health,config]=await Promise.all([api('/health'),api('/api/demo/config')]);
    $('health').className='health '+(health.status==='UP'?'ok':'bad');$('health').innerHTML='<i></i> '+(health.status==='UP'?'API online':'API unavailable');
    state.enabled=config.enabled===true;
    notice(state.enabled?'Evaluation mode enabled. Test orders only; no real payments.':'Evaluation mode disabled. The demo is read-only.','good');
  }catch(e){$('health').className='health bad';$('health').innerHTML='<i></i> API unavailable';notice('Could not connect: '+e.message+'. Reload after the server starts.','bad')}
  render();
}
void boot();
