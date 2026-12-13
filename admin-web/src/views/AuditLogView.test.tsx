import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { it, expect, vi } from "vitest";
import { AuditLogView } from "./AuditLogView";

it("requests additional pages and resets to page one for a server filter", async () => {
  const fetchAuditPage = vi.fn(async (entity: string, page: number) =>
    Array.from({length: page ? 1 : 101}, (_, i) => ({
      id: String(i), occurred_at: "2026-01-01", event: "UPDATE" as const,
      actor_user_id: null, entity: "feedback" as const, entity_key: entity + page + "-" + i,
      before_state: null, after_state: null
    })));
  render(<AuditLogView logs={[]} api={{fetchAuditPage}} />);
  await waitFor(() => expect(screen.getByText("Next")).toBeEnabled());
  fireEvent.click(screen.getByText("Next"));
  expect(await screen.findByText("all1-0")).toBeInTheDocument();
  fireEvent.change(screen.getByLabelText("Filter Entity"), {target: {value: "feedback"}});
  expect(await screen.findByText("feedback0-0")).toBeInTheDocument();
});
