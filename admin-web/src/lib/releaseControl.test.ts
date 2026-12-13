import { expect, it, vi } from "vitest";

vi.mock("./supabaseClient", () => ({
  RELEASE_CONTROL_ENDPOINT_ENABLED: true,
  SUPABASE_URL: "https://mock.invalid",
  SUPABASE_PUBLISHABLE_KEY: "test-only",
  getSupabaseClient: () => ({
    auth: { getSession: async () => ({ data: { session: { access_token: "mock-session" } } }) },
  }),
}));

it("sends an authenticated release action to the server and respects rejection", async () => {
  const request = vi.fn()
    .mockResolvedValueOnce({ ok: true, json: async () => ({ release: { id: "dummy" } }) })
    .mockResolvedValueOnce({ ok: false, status: 403, json: async () => ({ error: "Denied" }) });
  vi.stubGlobal("fetch", request);
  try {
    const { defaultControlCenterApi: api } = await import("./controlCenterApi");
    expect(api.isReleaseControlEnabled()).toBe(true);
    const action = { releaseId: "dummy", action: "pause" as const };
    expect((await api.transitionReleaseServerSide(action)).id).toBe("dummy");
    expect(request.mock.calls[0][0]).toBe("https://mock.invalid/functions/v1/release-control");
    expect(request.mock.calls[0][1].headers.Authorization).toBe("Bearer mock-session");
    expect(JSON.parse(request.mock.calls[0][1].body)).toMatchObject({ action: "pause", release_id: "dummy" });
    await expect(api.transitionReleaseServerSide(action)).rejects.toThrow("Denied");
  } finally {
    vi.unstubAllGlobals();
  }
});
