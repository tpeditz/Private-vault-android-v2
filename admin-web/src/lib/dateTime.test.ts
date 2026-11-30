import { describe, expect, it, vi } from "vitest";
import {
  getLocalTimezoneLabel,
  localInputToIsoUtc,
  parseLocalDateTimeInput,
  resolveScheduledTimestampInput,
  toLocalInputValue,
} from "./dateTime";

describe("dateTime helpers (BUG-001 & FINAL-04)", () => {
  it("formats ISO UTC timestamps to local datetime-local values and preserves local noon roundtrip", () => {
    const localNoon = new Date(2026, 10, 28, 12, 0, 0, 0);
    const iso = localNoon.toISOString();
    const formatted = toLocalInputValue(iso);
    expect(formatted).toBe("2026-11-28T12:00");

    const backToIso = localInputToIsoUtc(formatted);
    expect(backToIso).toBe(iso);
  });

  it("rejects impossible calendar dates like February 30 instead of rolling into March", () => {
    const res = parseLocalDateTimeInput("2026-02-30T12:00");
    expect(res.kind).toBe("invalid");
    expect(localInputToIsoUtc("2026-02-30T12:00")).toBeNull();

    const feb29NonLeap = parseLocalDateTimeInput("2026-02-29T09:15");
    expect(feb29NonLeap.kind).toBe("invalid");

    const feb29Leap = parseLocalDateTimeInput("2028-02-29T09:15");
    expect(feb29Leap.kind).toBe("valid");
  });

  it("detects DST spring-forward nonexistent wall times deterministically", () => {
    const hoursSpy = vi.spyOn(Date.prototype, "getHours").mockReturnValueOnce(3);
    try {
      const dstGap = parseLocalDateTimeInput("2026-03-08T02:30");
      expect(dstGap.kind).toBe("invalid");
      if (dstGap.kind === "invalid") {
        expect(dstGap.reason).toMatch(/Daylight Saving Time/i);
      }
    } finally {
      hoursSpy.mockRestore();
    }
  });

  it("distinguishes empty optional fields from malformed non-blank inputs and preserves untouched sub-minute ISO instants", () => {
    const blankOptional = resolveScheduledTimestampInput({
      rawInput: "",
      required: false,
      fieldLabel: "Ends At",
    });
    expect(blankOptional).toEqual({ ok: true, isoUtc: null });

    const blankRequired = resolveScheduledTimestampInput({
      rawInput: "   ",
      required: true,
      fieldLabel: "Starts At",
    });
    expect(blankRequired.ok).toBe(false);

    const badEnd = resolveScheduledTimestampInput({
      rawInput: "2026-02-30T12:00",
      required: false,
      fieldLabel: "Ends At",
    });
    expect(badEnd.ok).toBe(false);

    const exactOriginal = new Date(2026, 10, 28, 12, 0, 45, 789).toISOString();
    const preserved = resolveScheduledTimestampInput({
      rawInput: toLocalInputValue(exactOriginal),
      originalIso: exactOriginal,
      required: true,
      fieldLabel: "Starts At",
    });
    expect(preserved).toEqual({ ok: true, isoUtc: exactOriginal });
  });

  it("returns a human-readable local timezone label with UTC offset", () => {
    const label = getLocalTimezoneLabel(new Date(2026, 10, 28, 12, 0, 0, 0));
    expect(label).toMatch(/UTC[+-]\d{2}:\d{2}/);
  });
});
