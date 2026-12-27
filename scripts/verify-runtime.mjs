// Run from the repository root with Node 22+ and Docker Desktop.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHmac, randomBytes, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { setTimeout as wait } from 'node:timers/promises';

const network = 'tomato-check-' + randomUUID();
const db = network + '-db';
const app = network + '-app';
const secret = () => randomBytes(32).toString('base64');
const env = { ...process.env, DB_PASSWORD: secret(), JWT_SECRET: secret(), PAYMENT_WEBHOOK_SECRET: secret() };
env.POSTGRES_PASSWORD = env.DB_PASSWORD;
const docker = (...args) => execFileSync('docker', args, { env, encoding: 'utf8' }).trim();
const sql = query => docker('exec', db, 'psql', '-U', 'postgres', '-At', '-v', 'ON_ERROR_STOP=1', '-c', query);
let base;
let running = false;

async function until(description, check, seconds = 15) {
    const deadline = Date.now() + seconds * 1000;
    while (Date.now() < deadline) {
        if (await check()) return;
        await wait(250);
    }
    throw new Error('Timed out waiting for ' + description);
}

async function startApp(pauseWorker) {
    const start = performance.now();
    docker('run', '--rm', '-d', '--network', network, '--name', app, '--memory', '512m',
        '-p', '127.0.0.1::8080', '-e', 'DB_USERNAME=postgres', '-e', 'DB_PASSWORD',
        '-e', 'DB_URL=jdbc:postgresql://' + db + ':5432/postgres', '-e', 'JWT_SECRET',
        '-e', 'PAYMENT_WEBHOOK_SECRET', '-e', 'EVAL_ACTORS_ENABLED=true', '-e', 'OLLAMA_MODEL=',
        '-e', 'APP_DISPATCH_INITIALDELAYMS=' + (pauseWorker ? 3600000 : 0), 'tomato-live:final');
    running = true;
    base = 'http://' + docker('port', app, '8080/tcp');
    await until('Spring Boot', async () => {
        try {
            const response = await fetch(base + '/health', { signal: AbortSignal.timeout(1500) });
            return (await response.json()).status === 'UP';
        } catch { return false; }
    }, 100);
    console.log('Ready in', Math.round(performance.now() - start), 'ms');
}

function headers(actor) {
    return actor ? { Authorization: 'Bearer ' + actor.token } : {};
}

async function request(path, actor, body, extra = {}, expected = [200]) {
    const response = await fetch(base + '/api/' + path, {
        method: body === undefined ? 'GET' : 'POST',
        headers: { ...headers(actor), 'Content-Type': 'application/json', ...extra },
        body: JSON.stringify(body), signal: AbortSignal.timeout(20000)
    });
    assert(expected.includes(response.status), path + ' returned ' + response.status);
    return { code: response.status, data: await response.json() };
}

async function burst(label, count, concurrency, action) {
    const start = performance.now();
    const times = [];
    const results = [];
    let next = 0;
    await Promise.all(Array.from({length: concurrency}, async () => {
        while (next < count) {
            const i = next++;
            const before = performance.now();
            results[i] = await action(i);
            times.push(performance.now() - before);
        }
    }));
    const seconds = (performance.now() - start) / 1000;
    times.sort((a,b) => a-b);
    const percentile = p => Math.round(times[Math.ceil(count * p) - 1]);
    console.log(label, {count, concurrency, perSecond: Math.round(count/seconds), p50ms: percentile(.5), p95ms: percentile(.95)});
    return results;
}

async function ready(id, owner) {
    const event = { id: randomUUID(), type: 'payment.succeeded', data: {order_id: id, amount: 300} };
    const time = Math.floor(Date.now()/1000);
    const mac = createHmac('sha256', env.PAYMENT_WEBHOOK_SECRET).update(time + '.' + JSON.stringify(event)).digest('hex');
    await request('payments/webhook', null, event, {'X-Signature': 't=' + time + ',v1=' + mac});
    for (const status of ['ACCEPTED', 'READY']) await request('orders/' + id + '/status', owner, {status});
}

async function accept(actor, offer) {
    return request('riders/me/offers/' + offer + '/accept', actor, {}, {}, [200,409]);
}

async function watch(id, customer) {
    const response = await fetch(base + '/api/orders/' + id + '/track', {
        headers: headers(customer), signal: AbortSignal.timeout(60000)
    });
    assert.equal(response.status, 200);
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = '';
    async function readUntil(matches) {
        while (true) {
            const end = buffer.indexOf('\n');
            if (end < 0) {
                const chunk = await reader.read();
                assert(!chunk.done, 'SSE closed early');
                buffer += chunk.value;
                continue;
            }
            const line = buffer.slice(0, end);
            buffer = buffer.slice(end + 1);
            if (line.startsWith('data:') && matches(JSON.parse(line.slice(5)))) return;
        }
    }
    await readUntil(e => e.orderId === id && e.orderStatus === 'READY');
    return { readUntil, cancel: () => reader.cancel() };
}

async function exercise() {
    const {data: actors} = await request('eval/actors', null, {
        riders: 3, customers: 20, restaurants: 1, rider_capacity: 1, near: {lat:13.08, lng:80.27}
    });
    const [owner] = actors.restaurants;
    const [first, second, third] = actors.riders;
    const customer = actors.customers[0];
    const body = {restaurantId: owner.id, items:[{name:'Pizza', quantity:2, price:150}],
        destination:{latitude:13.12, longitude:80.27}};
    const create = (actor,key) => request('orders', actor, body, {'Idempotency-Key': key}, [200,201]);
    const retries = await burst('Same key', 20, 20, () => create(customer, 'retry'));
    assert.equal(retries.filter(r => r.code === 201).length, 1);
    assert.equal(new Set(retries.map(r => r.data.id)).size, 1);
    const orders = await burst('Distinct orders', 100, 20, i => create(actors.customers[i%20], randomUUID()));
    assert.equal(new Set(orders.map(r => r.data.id)).size, 100);
    assert.equal(sql('select count(*) from orders'), '101');
    const ids = [retries[0].data.id, orders[0].data.id];
    await Promise.all(ids.map(id => ready(id, owner)));
    assert.equal(sql("select count(*) from dispatch_jobs where status='PENDING'"), '2');
    assert.equal(sql("select count(*) from rider_offers"), '0');
    docker('kill', app);
    running = false;
    await until('container removal', () => !docker('ps','-a','--filter','name=^/' + app + '$','-q'));
    await startApp(false);
    const offers = async rider => (await request('riders/me/offers',rider)).data.offers;
    await until('both recovered offers', async () => (await offers(first)).length === 2);
    const recovered = await offers(first);
    assert.deepEqual(recovered.map(o => o.order_id).sort(), ids.sort());
    assert.equal(sql('select count(*) from rider_offers'), '2');
    console.log('Recovered both queued orders exactly once');
    const race = await Promise.all(recovered.map(o => accept(first,o.offer_id)));
    assert.deepEqual(race.map(r => r.code).sort(), [200,409]);
    const id = recovered[race.findIndex(r => r.code === 200)].order_id;
    assert.equal(sql("select count(*) from orders where rider_id is not null"), '1');
    assert.equal(sql("select count(*) from rider_offers where status='ACCEPTED'"), '1');
    console.log('One rider, two orders, capacity one: 200/409');

    const contested = orders[1].data.id;
    await ready(contested, owner);
    await until('second rider offer', async () => (await offers(second)).some(o => o.order_id === contested));
    const offer = (await offers(second)).find(o => o.order_id === contested);
    // Simulate a competing offer for the same order, normally prevented by dispatch.
    const rival = randomUUID();
    sql("insert into rider_offers(id,created_at,expires_at,status,order_id,rider_id) values ('" +
        rival + "',now(),now()+interval '30 seconds','PENDING','" + contested + "','" + third.id + "')");
    const competing = await Promise.all([accept(second,offer.offer_id), accept(third,rival)]);
    assert.deepEqual(competing.map(r => r.code).sort(), [200,409]);
    assert.equal(sql("select count(*) from rider_offers where status='ACCEPTED' and order_id='" + contested + "'"), '1');
    console.log('Two riders, one order: 200/409');

    const viewers = await Promise.all(Array.from({length:20}, () => watch(id,customer)));
    await Promise.all(viewers.splice(0,5).map(v => v.cancel()));
    const ping = latitude => request('riders/me/location',first,{latitude,longitude:80.27});
    const received = Promise.all(viewers.map(v => v.readUntil(e => e.rider?.latitude === 13.11)));
    await burst('Same rider pings', 500, 16, i => ping(13.08 + i/100000));
    await ping(13.11);
    await received;
    assert.equal(sql("select count(*) from rider_locations where rider_id='" + first.id + "' and latitude=13.11"),'1');
    assert.equal(sql("select count(*) from rider_locations"), '3');
    for (const status of ['PICKED_UP','DELIVERED']) {
        await request('orders/' + id + '/status',first,{status});
        await Promise.all(viewers.map(v => v.readUntil(e => e.orderStatus === status &&
            (status === 'DELIVERED' ? e.rider.latitude === null : e.etaDestination === 'CUSTOMER'))));
    }
    console.log('20 SSE initial snapshots, 5 disconnects, 15 final positions, pickups and deliveries');
}

docker('network','create',network);
try {
    docker('run','--rm','-d','--name',db,'--network',network,'-e','POSTGRES_PASSWORD','postgres:16');
    await until('PostgreSQL', () => {
        try {
            execFileSync('docker',['exec',db,'pg_isready','-h','127.0.0.1','-U','postgres'],{stdio:'ignore'});
            return true;
        } catch { return false; }
    }, 45);
    execFileSync('docker',['exec','-i',db,'psql','-U','postgres','-v','ON_ERROR_STOP=1'],
        {input:readFileSync('db/init.sql')});
    await startApp(true);
    await exercise();
    const lines = docker('logs',app).split('\n');
    const errors = lines.filter(line => line.includes(' ERROR '));
    if (errors.length) {
        const first = lines.indexOf(errors[0]);
        console.error(lines.slice(first, first + 10).join('\n'));
    }
    console.log('Application errors:', errors.length);
    assert.equal(errors.length,0);
} finally {
    if (running) docker('stop',app);
    docker('stop',db);
    docker('network','rm',network);
}
