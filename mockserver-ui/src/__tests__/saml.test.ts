import { describe, it, expect, vi, afterEach } from 'vitest';
import { createSamlProvider } from '../lib/saml';

const params = { host: '127.0.0.1', port: '1080', secure: false };
afterEach(() => { vi.restoreAllMocks(); });

describe('createSamlProvider', () => {
  it('PUTs the config to /mockserver/saml and returns the created-expectation count', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ ok: true, json: async () => [{ id: '1' }, { id: '2' }] });
    vi.stubGlobal('fetch', fetchMock);

    const count = await createSamlProvider(params, {
      idpEntityId: 'http://idp',
      assertionConsumerServiceUrl: 'http://sp/acs',
      attributes: { role: 'admin' },
    });
    expect(count).toBe(2);
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('http://127.0.0.1:1080/mockserver/saml');
    expect((init as RequestInit).method).toBe('PUT');
    expect(JSON.parse((init as RequestInit).body as string)).toEqual({
      idpEntityId: 'http://idp',
      assertionConsumerServiceUrl: 'http://sp/acs',
      attributes: { role: 'admin' },
    });
  });

  it("throws the server's error on failure", async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 400, statusText: 'Bad Request', text: async () => 'bad acs url' }));
    await expect(createSamlProvider(params, {})).rejects.toMatchObject({ status: 400, message: 'bad acs url' });
  });

  it('returns 0 when the server body is not an array', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({}) }));
    expect(await createSamlProvider(params, {})).toBe(0);
  });
});
