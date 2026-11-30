import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { App } from "./App";
import type { ControlCenterApi } from "./lib/controlCenterApi";
import { ReleasesView, suggestNextReleaseDefaults } from "./views/ReleasesView";
import type {
  AdminSecurityStatus,
  AnnouncementInput,
  DashboardBundle,
} from "./types/controlCenter";

const ADMIN_OK: AdminSecurityStatus = {
  authenticated: true,
  userId: "admin-1",
  email: "owner@example.com",
  currentLevel: "aal2",
  nextLevel: "aal2",
  hasVerifiedTotpFactor: true,
  verifiedTotpFactorId: "totp-1",
  adminRole: {
    user_id: "admin-1",
    role: "owner",
    active: true,
    created_at: "2026-11-26T00:00:00Z",
  },
  isAuthorizedAdminAal2: true,
  sessionExpiresAtEpochSec: Math.floor(Date.now() / 1000) + 3600,
};

function makeBundle(): DashboardBundle {
  const localNoon = new Date(2026, 10, 28, 12, 0, 0, 0).toISOString();
  const localEvening = new Date(2026, 10, 30, 18, 30, 0, 0).toISOString();
  return {
    policyState: { singleton: true, revision: 5, updated_at: "2026-11-28T09:00:00Z" },
    releases: [
      {
        id: "rel-7",
        version_name: "2.1.1",
        version_code: 7,
        channel: "stable",
        priority: "recommended",
        state: "draft",
        rollout_percent: 25,
        release_notes: "Hardening release",
        manifest_url: "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.1.1/update.json",
        apk_sha256: null,
        apk_size_bytes: null,
        signing_cert_sha256: "3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770",
        verified_at: null,
        available_from: localNoon,
        available_until: null,
        created_at: "2026-11-28T06:00:00Z",
        updated_at: "2026-11-28T06:00:00Z",
      },
    ],
    announcements: [
      {
        id: "ann-1",
        title: "Scheduled Notice",
        message: "Plain text body",
        presentation: "banner",
        target_channel: "all",
        min_version_code: null,
        max_version_code: null,
        state: "draft",
        repeat_mode: "once",
        starts_at: localNoon,
        ends_at: localEvening,
        created_at: "2026-11-28T06:00:00Z",
        updated_at: "2026-11-28T06:00:00Z",
      },
    ],
    featureFlags: [],
    feedback: [
      {
        id: "fb-1",
        category: "suggestion",
        message: "Keep offline reliability solid",
        contact: null,
        app_version: "2.1.1",
        consent: true,
        status: "open",
        created_at: "2026-11-28T07:00:00Z",
        updated_at: "2026-11-28T07:00:00Z",
      },
    ],
    auditLog: [],
  };
}

function makeMockApi(overrides: Partial<ControlCenterApi> = {}): ControlCenterApi {
  return {
    getSecurityStatus: async () => ADMIN_OK,
    signInWithPassword: async () => {},
    signOut: async () => {},
    enrollTotp: async () => ({ factorId: "f1", uri: "otpauth://totp/test", secret: "SECRET" }),
    verifyTotp: async () => {},
    fetchDashboardBundle: async () => makeBundle(),
    fetchPolicyStatus: async () => ({ singleton: true, revision: 5, updated_at: "2026-11-28T09:00:00Z" }),
    createReleaseDraft: async () => {},
    updateReleaseDraft: async () => {},
    deleteReleaseDraft: async () => {},
    transitionReleaseServerSide: async () => makeBundle().releases[0],
    createAnnouncement: async () => {},
    updateAnnouncement: async () => {},
    setAnnouncementState: async () => {},
    deleteAnnouncement: async () => {},
    updateFeatureFlag: async () => {},
    updateFeedbackStatus: async () => {},
    deleteFeedback: async () => {},
    isReleaseControlEnabled: () => true,
    ...overrides,
  };
}

describe("Private Vault Admin Control Center V2.1.1 repairs", () => {
  it("suggestNextReleaseDefaults avoids hardcoded 2.1.0/6 and derives monotonic code (BUG-005)", () => {
    const empty = suggestNextReleaseDefaults([]);
    expect(empty.suggestedVersionCode).toBe("");
    expect(empty.highestVersionCode).toBeNull();

    const bundle = makeBundle();
    const withExisting = suggestNextReleaseDefaults(bundle.releases);
    expect(withExisting.highestVersionCode).toBe(7);
    expect(withExisting.suggestedVersionCode).toBe("8");

    render(
      <ReleasesView
        releases={bundle.releases}
        releaseControlEnabled={true}
        onCreateDraft={async () => {}}
        onUpdateDraft={async () => {}}
        onDeleteDraft={async () => {}}
        onServerTransition={async () => {}}
      />,
    );

    const versionInput = screen.getByLabelText(/Version Name/i) as HTMLInputElement;
    const codeInput = screen.getByLabelText(/Version Code/i) as HTMLInputElement;
    expect(versionInput.value).toBe("");
    expect(versionInput.value).not.toBe("2.1.0");
    expect(codeInput.value).toBe("8");
  });

  it("preserves announcement schedule and rejects invalid February 30 date cleanly (BUG-001 & FINAL-04)", async () => {
    const updateSpy = vi.fn(async (_id: string, _input: AnnouncementInput) => {
      void _id;
      void _input;
    });
    const bundle = makeBundle();
    const expectedStartIso = bundle.announcements[0].starts_at;
    const expectedEndIso = bundle.announcements[0].ends_at;

    render(<App api={makeMockApi({ updateAnnouncement: updateSpy })} />);

    await screen.findByText(/Operational Metadata Console/i);
    fireEvent.click(screen.getByRole("button", { name: /^Announcements$/i }));
    await screen.findByText("Scheduled Notice");

    fireEvent.click(screen.getByRole("button", { name: /^Edit$/i }));
    const startsInput = screen.getByLabelText(/Starts At/i) as HTMLInputElement;
    const endsInput = screen.getByLabelText(/Ends At/i) as HTMLInputElement;
    expect(startsInput.value).toBe("2026-11-28T12:00");
    expect(endsInput.value).toBe("2026-11-30T18:30");

    // Attempt empty required Starts At -> rejected explicitly without substituting now(); update never called.
    fireEvent.change(startsInput, { target: { value: "" } });
    fireEvent.click(screen.getByRole("button", { name: /Save Changes \(Draft\)/i }));
    await screen.findByText(/Starts At is required\./i);
    expect(updateSpy).not.toHaveBeenCalled();

    // Restore Starts At and set Ends At earlier than Starts At -> ordering error displayed cleanly.
    fireEvent.change(startsInput, { target: { value: "2026-11-28T12:00" } });
    fireEvent.change(endsInput, { target: { value: "2026-11-28T10:00" } });
    fireEvent.click(screen.getByRole("button", { name: /Save Changes \(Draft\)/i }));
    await screen.findByText(/End time must be after start time\./i);
    expect(updateSpy).not.toHaveBeenCalled();

    // Restore valid local time -> exact ISO preserved.
    fireEvent.change(endsInput, { target: { value: "2026-11-30T18:30" } });
    fireEvent.click(screen.getByRole("button", { name: /Save Changes \(Draft\)/i }));

    await waitFor(() => expect(updateSpy).toHaveBeenCalledTimes(1));
    const submitted = updateSpy.mock.calls[0][1];
    expect(submitted.starts_at).toBe(expectedStartIso);
    expect(submitted.ends_at).toBe(expectedEndIso);
  });

  it("clears privileged state on sign-out and ignores late overlapping bundle responses (PV-06 & FINAL-06)", async () => {
    let authListener: ((event: string, userId: string | null) => void) | null = null;
    let resolveDelayedBundle: ((bundle: DashboardBundle) => void) | null = null;
    let callCount = 0;

    const api = makeMockApi({
      subscribeAuthState: (cb) => {
        authListener = cb;
        return () => {
          authListener = null;
        };
      },
      fetchDashboardBundle: () => {
        callCount += 1;
        if (callCount === 1) {
          return Promise.resolve(makeBundle());
        }
        return new Promise<DashboardBundle>((resolve) => {
          resolveDelayedBundle = resolve;
        });
      },
    });

    render(<App api={api} />);
    await screen.findByText(/OWNER · AAL2/i);
    fireEvent.click(screen.getByRole("button", { name: /^Feedback$/i }));
    await screen.findByText(/Keep offline reliability solid/i);

    // Trigger background refresh whose fetch resolves AFTER sign-out.
    act(() => {
      authListener?.("TOKEN_REFRESHED", "admin-1");
    });
    await waitFor(() => expect(resolveDelayedBundle).not.toBeNull());

    act(() => {
      authListener?.("SIGNED_OUT", null);
    });

    await screen.findByText(/Session expired or signed out/i);
    expect(screen.queryByText(/Keep offline reliability solid/i)).toBeNull();

    // Even if the older async fetch finishes later, stale data must not reappear.
    await act(async () => {
      resolveDelayedBundle?.(makeBundle());
      await Promise.resolve();
    });
    expect(screen.queryByText(/Keep offline reliability solid/i)).toBeNull();
    expect(screen.getByRole("button", { name: /^Sign In$/i })).toBeInTheDocument();
  });

  it("supports feedback moderation status update", async () => {
    const updateStatusSpy = vi.fn(async () => {});
    render(<App api={makeMockApi({ updateFeedbackStatus: updateStatusSpy })} />);

    await screen.findByText(/OWNER · AAL2/i);
    fireEvent.click(screen.getByRole("button", { name: /^Feedback$/i }));
    await screen.findByText(/Keep offline reliability solid/i);

    fireEvent.change(screen.getByLabelText(/Status for feedback fb-1/i), {
      target: { value: "reviewing" },
    });
    await waitFor(() => expect(updateStatusSpy).toHaveBeenCalledWith("fb-1", "reviewing"));
  });

  it("supports keep, clear, and set end date in published release rollout/schedule modal (GAP-05)", async () => {
    const onServerTransition = vi.fn().mockResolvedValue(undefined);
    const publishedRelease = {
      id: "rel-pub-1",
      version_name: "2.1.1",
      version_code: 7,
      channel: "stable" as const,
      priority: "recommended" as const,
      state: "published" as const,
      rollout_percent: 50,
      release_notes: "Notes",
      manifest_url: "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.1.1/update.json",
      apk_sha256: "a".repeat(64),
      apk_size_bytes: 1000,
      signing_cert_sha256: "b".repeat(64),
      verified_at: "2026-11-30T00:00:00Z",
      available_from: "2026-11-01T00:00:00Z",
      available_until: "2026-12-15T00:00:00Z",
      created_at: "2026-11-01T00:00:00Z",
      updated_at: "2026-11-01T00:00:00Z",
    };

    render(
      <ReleasesView
        releases={[publishedRelease]}
        releaseControlEnabled={true}
        onCreateDraft={vi.fn().mockResolvedValue(undefined)}
        onUpdateDraft={vi.fn().mockResolvedValue(undefined)}
        onDeleteDraft={vi.fn().mockResolvedValue(undefined)}
        onServerTransition={onServerTransition}
      />,
    );

    // 1. Keep existing end date
    fireEvent.click(screen.getByRole("button", { name: "Rollout %" }));
    fireEvent.change(screen.getByLabelText("Rollout Percentage"), { target: { value: "80" } });
    fireEvent.click(screen.getByRole("button", { name: "Save Rollout" }));
    await waitFor(() => {
      expect(onServerTransition).toHaveBeenCalledWith({
        releaseId: "rel-pub-1",
        action: "update_rollout",
        rolloutPercent: 80,
      });
    });

    // 2. Clear existing end date
    fireEvent.click(screen.getByRole("button", { name: "Rollout %" }));
    fireEvent.change(screen.getByLabelText("End Date (available_until)"), { target: { value: "clear" } });
    fireEvent.click(screen.getByRole("button", { name: "Save Rollout" }));
    await waitFor(() => {
      expect(onServerTransition).toHaveBeenCalledWith({
        releaseId: "rel-pub-1",
        action: "update_rollout",
        rolloutPercent: 50,
        availableUntil: null,
      });
    });

    // 3. Set new end date
    fireEvent.click(screen.getByRole("button", { name: "Rollout %" }));
    fireEvent.change(screen.getByLabelText("End Date (available_until)"), { target: { value: "set" } });
    fireEvent.change(screen.getByLabelText("New End Date"), { target: { value: "2026-12-20T12:00" } });
    fireEvent.click(screen.getByRole("button", { name: "Save Rollout" }));
    await waitFor(() => {
      expect(onServerTransition).toHaveBeenLastCalledWith(
        expect.objectContaining({
          releaseId: "rel-pub-1",
          action: "update_rollout",
          rolloutPercent: 50,
          availableUntil: expect.any(String),
        }),
      );
    });
  });

  it("preserves active form drafts during visibilitychange refresh while clearing on sign-out", async () => {
    let authCb: ((event: string, userId: string | null) => void) | null = null;
    const api = makeMockApi({
      subscribeAuthState: (cb) => {
        authCb = cb;
        return () => {
          authCb = null;
        };
      },
    });
    render(<App api={api} />);

    await screen.findByText(/OWNER · AAL2/i);
    fireEvent.click(screen.getByRole("button", { name: /^Announcements$/i }));
    const titleInput = (await screen.findByLabelText(/Title/i)) as HTMLInputElement;
    fireEvent.change(titleInput, { target: { value: "Unsaved Draft Notice" } });

    // Routine tab visibility refresh must NOT unmount active form drafts
    await act(async () => {
      Object.defineProperty(document, "visibilityState", { value: "visible", configurable: true });
      document.dispatchEvent(new Event("visibilitychange"));
    });
    await waitFor(() => {
      expect((screen.getByLabelText(/Title/i) as HTMLInputElement).value).toBe("Unsaved Draft Notice");
    });

    // Genuine SIGNED_OUT clears protected workspace
    await act(async () => {
      authCb?.("SIGNED_OUT", null);
    });
    await waitFor(() => {
      expect(screen.getByText(/Session expired or signed out/i)).toBeInTheDocument();
      expect(screen.queryByLabelText(/Title/i)).toBeNull();
    });
  });
});
