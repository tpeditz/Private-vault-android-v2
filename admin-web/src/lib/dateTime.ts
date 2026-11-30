/**
 * Strict local date-time conversion and calendar/DST validation helpers
 * for HTML `<input type="datetime-local">` controls and ISO-8601 UTC timestamps.
 */

export type DateTimeParseResult =
  | { kind: "empty" }
  | { kind: "valid"; isoUtc: string; utcOffsetLabel: string; isAmbiguousDst: boolean }
  | { kind: "invalid"; reason: string };

export function formatUtcOffsetForDate(date: Date): string {
  const offsetMinutes = -date.getTimezoneOffset();
  const sign = offsetMinutes >= 0 ? "+" : "-";
  const abs = Math.abs(offsetMinutes);
  const hh = String(Math.floor(abs / 60)).padStart(2, "0");
  const mm = String(abs % 60).padStart(2, "0");
  return `UTC${sign}${hh}:${mm}`;
}

export function getLocalTimezoneLabel(now: Date = new Date()): string {
  const utcOffset = formatUtcOffsetForDate(now);
  try {
    const iana = Intl.DateTimeFormat().resolvedOptions().timeZone;
    return iana ? `${iana} (${utcOffset})` : utcOffset;
  } catch {
    return utcOffset;
  }
}

export function toLocalInputValue(iso: string | null | undefined): string {
  if (!iso) return "";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return "";
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

export function parseLocalDateTimeInput(rawValue: string): DateTimeParseResult {
  const trimmed = rawValue.trim();
  if (!trimmed) {
    return { kind: "empty" };
  }

  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?$/.exec(trimmed);
  if (!match) {
    return {
      kind: "invalid",
      reason: "Enter a complete local date and time (YYYY-MM-DD HH:MM).",
    };
  }

  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = match[6] ? Number(match[6]) : 0;

  if (month < 1 || month > 12 || day < 1 || day > 31 || hour > 23 || minute > 59 || second > 59) {
    return {
      kind: "invalid",
      reason: "Invalid calendar date or time value.",
    };
  }

  const localDate = new Date(0);
  localDate.setFullYear(year, month - 1, day);
  localDate.setHours(hour, minute, second, 0);

  if (
    Number.isNaN(localDate.getTime()) ||
    localDate.getFullYear() !== year ||
    localDate.getMonth() !== month - 1 ||
    localDate.getDate() !== day
  ) {
    return {
      kind: "invalid",
      reason: "Invalid calendar date (such as February 30). Choose an existing date.",
    };
  }

  // Detect spring-forward nonexistent wall times where Date silently advances the hour/minute.
  if (
    localDate.getHours() !== hour ||
    localDate.getMinutes() !== minute ||
    localDate.getSeconds() !== second
  ) {
    return {
      kind: "invalid",
      reason: "That local time does not exist due to a Daylight Saving Time transition. Choose a valid local time.",
    };
  }

  // Detect ambiguous fall-back repeated hour deterministically resolved to the local JS Date instant.
  const oneHourEarlierOffset = new Date(localDate.getTime() - 3_600_000).getTimezoneOffset();
  const oneHourLaterOffset = new Date(localDate.getTime() + 3_600_000).getTimezoneOffset();
  const isAmbiguousDst = oneHourEarlierOffset !== oneHourLaterOffset &&
    (localDate.getTimezoneOffset() === oneHourEarlierOffset || localDate.getTimezoneOffset() === oneHourLaterOffset);

  return {
    kind: "valid",
    isoUtc: localDate.toISOString(),
    utcOffsetLabel: formatUtcOffsetForDate(localDate),
    isAmbiguousDst,
  };
}

export function localInputToIsoUtc(localValue: string): string | null {
  const parsed = parseLocalDateTimeInput(localValue);
  return parsed.kind === "valid" ? parsed.isoUtc : null;
}

export function resolveScheduledTimestampInput(options: {
  rawInput: string;
  originalIso?: string | null;
  required: boolean;
  fieldLabel: string;
}): { ok: true; isoUtc: string | null } | { ok: false; error: string } {
  const parsed = parseLocalDateTimeInput(options.rawInput);
  if (parsed.kind === "empty") {
    if (options.required) {
      return { ok: false, error: `${options.fieldLabel} is required.` };
    }
    return { ok: true, isoUtc: null };
  }
  if (parsed.kind === "invalid") {
    return { ok: false, error: `${options.fieldLabel}: ${parsed.reason}` };
  }

  // Preserve exact stored instant (including seconds/ms) when the admin has not modified an existing timestamp.
  if (options.originalIso) {
    const origDate = new Date(options.originalIso);
    const origLocal = toLocalInputValue(options.originalIso);
    if (!Number.isNaN(origDate.getTime()) && origLocal && options.rawInput.trim() === origLocal) {
      return { ok: true, isoUtc: origDate.toISOString() };
    }
  }

  return { ok: true, isoUtc: parsed.isoUtc };
}
