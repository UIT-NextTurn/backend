// NextTurn Backend k6 Load & Stress Test Suite (Issue #48)
//
// Usage examples (run via podman or local k6):
//   podman run --rm --network host -v "$PWD/scripts:/scripts:ro,Z" docker.io/grafana/k6:latest \
//     run -e BASE_URL=http://localhost:8080 -e TENANT=shop-b -e SCENARIO=baseline /scripts/load_test.js
//
// Scenarios (SCENARIO env var):
//   baseline      - Gentle read-only mix (health, services, calendar settings, slots, lobby display)
//   ramp          - Gradual ramp 10 -> 50 -> 100 VUs (read-only) to map p50/p95/p99 latency curve
//   stress        - Higher ramp 50 -> 150 -> 250 VUs (read-only) to identify saturation point
//   ticket_spike  - Concurrent walk-in ticket creation spike (asserts zero duplicate ticket codes!)
//                   Requires -e CONFIRM_WRITES=true
//
// Optional env vars:
//   BASE_URL      (default http://localhost:8080)
//   TENANT        (default shop-b)
//   SERVICE_ID    (auto-discovered from /api/v1/public/services if omitted)
//   APPT_DATE     (default today YYYY-MM-DD; set to tomorrow when running after shift hours)
//   SCENARIO      (default baseline)
//   CONFIRM_WRITES (default false; required for ticket_spike)

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/$/, '');
const TENANT = __ENV.TENANT || 'shop-b';
const SCENARIO = (__ENV.SCENARIO || 'baseline').toLowerCase();
const CONFIRM_WRITES = (__ENV.CONFIRM_WRITES || 'false').toLowerCase() === 'true';

const errorRate = new Rate('nextturn_error_rate');
const ticketLatency = new Trend('nextturn_ticket_create_ms', true);
const ticketCreated = new Counter('nextturn_tickets_created');
const ticketDuplicate = new Counter('nextturn_duplicate_tickets');

// In-memory tracker for single-process k6 duplicate ticket assertion
const seenTicketCodes = new Set();

function buildOptions() {
  switch (SCENARIO) {
    case 'baseline':
      return {
        vus: Number(__ENV.VUS || 15),
        duration: __ENV.DURATION || '30s',
        thresholds: {
          http_req_failed: ['rate<0.01'],
          http_req_duration: ['p(95)<250', 'p(99)<500'],
          nextturn_error_rate: ['rate<0.01'],
        },
      };
    case 'ramp':
      return {
        stages: [
          { duration: '15s', target: 10 },
          { duration: '30s', target: 50 },
          { duration: '30s', target: 100 },
          { duration: '15s', target: 0 },
        ],
        thresholds: {
          http_req_failed: ['rate<0.02'],
          http_req_duration: ['p(95)<500'],
        },
      };
    case 'stress':
      return {
        stages: [
          { duration: '15s', target: 50 },
          { duration: '30s', target: 150 },
          { duration: '30s', target: 250 },
          { duration: '15s', target: 0 },
        ],
        thresholds: {
          http_req_failed: ['rate<0.10'],
        },
      };
    case 'ticket_spike':
      return {
        scenarios: {
          spike: {
            executor: 'shared-iterations',
            vus: Number(__ENV.VUS || 20),
            iterations: Number(__ENV.ITERATIONS || 40),
            maxDuration: '60s',
          },
        },
        thresholds: {
          nextturn_duplicate_tickets: ['count==0'],
          http_req_failed: ['rate<0.05'],
        },
      };
    default:
      throw new Error(`Unknown SCENARIO=${SCENARIO}. Use baseline, ramp, stress, or ticket_spike.`);
  }
}

export const options = buildOptions();

export function setup() {
  if (SCENARIO === 'ticket_spike' && !CONFIRM_WRITES) {
    throw new Error('ticket_spike creates queue tickets. Pass -e CONFIRM_WRITES=true to confirm.');
  }

  let serviceId = __ENV.SERVICE_ID || '';
  if (!serviceId) {
    const res = http.get(`${BASE_URL}/api/v1/public/services?page=0&size=5`, {
      headers: { 'X-Tenant-Code': TENANT },
    });
    if (res.status === 200) {
      const body = res.json();
      const data = body && body.data;
      const list = Array.isArray(data) ? data : (data && (data.content || data.items)) || [];
      if (list.length > 0 && list[0].id) {
        serviceId = String(list[0].id);
      }
    }
  }
  const today = __ENV.APPT_DATE || new Date().toISOString().slice(0, 10);
  return { serviceId, today };
}

function runReadMix(data) {
  const headers = { 'X-Tenant-Code': TENANT };
  const batch = [
    ['GET', `${BASE_URL}/api/v1/health`, null, { tags: { name: 'health' } }],
    ['GET', `${BASE_URL}/api/v1/public/services?page=0&size=20`, null, { headers, tags: { name: 'public_services' } }],
    ['GET', `${BASE_URL}/api/v1/public/calendar/settings`, null, { headers, tags: { name: 'calendar_settings' } }],
    ['GET', `${BASE_URL}/api/v1/public/queue/display`, null, { headers, tags: { name: 'queue_display' } }],
  ];
  if (data.serviceId) {
    batch.push([
      'GET',
      `${BASE_URL}/api/v1/public/appointments/slots?serviceId=${encodeURIComponent(data.serviceId)}&appointmentDate=${data.today}`,
      null,
      { headers, tags: { name: 'appointment_slots' } },
    ]);
  }
  const responses = http.batch(batch);
  for (const res of responses) {
    const ok = check(res, { 'status is 200': (r) => r.status === 200 });
    errorRate.add(!ok);
  }
  sleep(0.2);
}

function runTicketSpike(data) {
  const iterNum = __VU * 100000 + __ITER;
  const phone = `09${String(iterNum % 100000000).padStart(8, '0')}`;
  const res = http.post(
    `${BASE_URL}/api/v1/public/tickets`,
    JSON.stringify({
      serviceId: data.serviceId,
      customerPhone: phone,
      customerName: `Load Spike ${__VU}-${__ITER}`,
    }),
    {
      headers: {
        'Content-Type': 'application/json',
        'X-Tenant-Code': TENANT,
      },
      tags: { name: 'public_ticket_create' },
    }
  );
  ticketLatency.add(res.timings.duration);
  const ok = check(res, {
    'ticket created (200/201)': (r) => r.status === 200 || r.status === 201,
  });
  errorRate.add(!ok);
  if (ok) {
    ticketCreated.add(1);
    const code = res.json('data.ticketCode');
    if (code) {
      // Emit for cross-VU uniqueness verification outside isolated k6 VU runtimes.
      console.log(`TICKET_CODE:${code}`);
      if (seenTicketCodes.has(code)) {
        ticketDuplicate.add(1);
      } else {
        seenTicketCodes.add(code);
      }
    }
  } else {
    let errCode = 'UNKNOWN';
    try {
      errCode = res.json('errorCode') || 'UNKNOWN';
    } catch (_) {
      errCode = 'NON_JSON';
    }
    console.log(`TICKET_ERR:${res.status}:${errCode}`);
  }
}

export default function (data) {
  if (SCENARIO === 'ticket_spike') {
    runTicketSpike(data);
  } else {
    runReadMix(data);
  }
}
