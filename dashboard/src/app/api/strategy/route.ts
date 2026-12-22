import { engine } from '@/lib/backend';

export async function PUT(req: Request): Promise<Response> {
  return engine('/v1/routing/strategy', 'PUT', await req.text());
}
