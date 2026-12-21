import type { FastifyInstance, FastifyReply, FastifyRequest } from 'fastify';
import type { ZodType } from 'zod';
import {
  chargeRequestSchema,
  errorBody,
  gatewayParam,
  refundRequestSchema,
  voidRequestSchema,
} from '../model/api.js';
import type { RestResult } from '../gateway/gateway.js';
import type { Simulator } from '../simulator.js';
import { settlementCsv } from '../gateway/settlement.js';

const sleep = (ms: number): Promise<void> =>
  new Promise((resolve) => {
    setTimeout(resolve, ms);
  });

function badRequest(reply: FastifyReply, message: string, details?: unknown): FastifyReply {
  return reply.code(400).send(errorBody('invalid_request', message, details));
}

/** Gateway-facing API, one copy per simulated gateway under /gateways/{alpha|beta|gamma}. */
export function gatewayRoutes(app: FastifyInstance, sim: Simulator): void {
  const resolve = (req: FastifyRequest, reply: FastifyReply) => {
    const parsed = gatewayParam.safeParse((req.params as Record<string, unknown>)['gateway']);
    if (!parsed.success) {
      void reply.code(404).send(errorBody('unknown_gateway', 'No such gateway'));
      return undefined;
    }
    return sim.gateways[parsed.data];
  };

  const body = <T>(req: FastifyRequest, reply: FastifyReply, schema: ZodType<T>): T | undefined => {
    const parsed = schema.safeParse(req.body);
    if (!parsed.success) {
      void badRequest(reply, 'Invalid request body', parsed.error.issues);
      return undefined;
    }
    return parsed.data;
  };

  const idemKey = (req: FastifyRequest, reply: FastifyReply): string | undefined => {
    const key = req.headers['idempotency-key'];
    if (typeof key !== 'string' || key.length === 0 || key.length > 128) {
      void badRequest(reply, 'Idempotency-Key header is required (1-128 characters)');
      return undefined;
    }
    return key;
  };

  const send = (reply: FastifyReply, r: RestResult): FastifyReply => {
    if (r.headers) void reply.headers(r.headers);
    return reply.code(r.http).send(r.body);
  };

  app.post('/gateways/:gateway/charges', async (req, reply) => {
    const gw = resolve(req, reply);
    const key = idemKey(req, reply);
    const charge = gw && key ? body(req, reply, chargeRequestSchema) : undefined;
    if (!gw || !key || !charge) return reply;

    const result = gw.charge(key, charge);
    if (result.outcome.kind === 'timeout') {
      // Simulate a lost response: hold the connection (or not) and then drop it without replying.
      if (result.timeoutMode === 'hang') await sleep(result.hangMs);
      reply.hijack();
      req.raw.socket.destroy();
      return reply;
    }
    await sleep(result.latencyMs);
    return send(reply, result.outcome);
  });

  app.get('/gateways/:gateway/charges/:key', (req, reply) => {
    const gw = resolve(req, reply);
    if (!gw) return reply;
    return send(reply, gw.getCharge((req.params as Record<string, string>)['key'] ?? ''));
  });

  app.post('/gateways/:gateway/refunds', (req, reply) => {
    const gw = resolve(req, reply);
    const key = idemKey(req, reply);
    const parsed = gw && key ? body(req, reply, refundRequestSchema) : undefined;
    if (!gw || !key || !parsed) return reply;
    return send(reply, gw.refund(key, parsed));
  });

  app.post('/gateways/:gateway/voids', (req, reply) => {
    const gw = resolve(req, reply);
    const key = idemKey(req, reply);
    const parsed = gw && key ? body(req, reply, voidRequestSchema) : undefined;
    if (!gw || !key || !parsed) return reply;
    return send(reply, gw.void(key, parsed));
  });

  app.get('/gateways/:gateway/settlements', (req, reply) => {
    const gw = resolve(req, reply);
    if (!gw) return reply;
    const date = (req.query as Record<string, unknown>)['date'];
    if (typeof date !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(date)) {
      return badRequest(reply, 'query parameter date=YYYY-MM-DD is required');
    }
    return reply.type('text/csv').send(settlementCsv(gw.charges.values(), date));
  });
}
