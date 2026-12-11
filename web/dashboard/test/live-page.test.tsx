import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { I18nContext, i18n } from "../src/i18n";
import type { LiveEvent } from "../src/live";
import { Live } from "../src/pages/Live";

class FakeSource {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSED = 2;
  static last: FakeSource;
  readyState = 0;
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onmessage: ((m: { data: string }) => void) | null = null;
  private named = new Map<string, () => void>();
  constructor(readonly url: string) {
    FakeSource.last = this;
  }
  addEventListener(type: string, f: () => void) {
    this.named.set(type, f);
  }
  close() {
    this.readyState = 2;
  }
  open() {
    this.readyState = 1;
    this.onopen?.();
  }
  send(e: Partial<LiveEvent> & { payment_id: string; type: string }) {
    this.onmessage?.({ data: JSON.stringify({ id: `evt_${Math.random()}`, occurred_at: "2027-01-13T08:00:00Z", amount: "87.50", currency: "ILS", merchant_id: "mer_001", ...e }) });
  }
  emit(type: string) {
    this.named.get(type)?.();
  }
}

function mockMatchMedia(reduced: boolean) {
  window.matchMedia = ((q: string) => ({ matches: reduced && q.includes("reduce"), media: q, addEventListener: () => {}, removeEventListener: () => {} })) as unknown as typeof window.matchMedia;
}

const tick = (ms = 250) => act(() => void vi.advanceTimersByTime(ms));

function show() {
  render(
    <I18nContext.Provider value={i18n("en")}>
      <Live />
    </I18nContext.Provider>,
  );
  const s = FakeSource.last;
  act(() => s.open());
  return s;
}

const station = (name: string) => screen.getByRole("list", { name });
const dots = (name: string) => within(station(name)).queryAllByRole("button");

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["setInterval", "clearInterval", "setTimeout", "clearTimeout", "performance", "Date"] });
  vi.stubGlobal("EventSource", FakeSource);
  mockMatchMedia(false);
  window.history.replaceState(null, "", "/live");
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("Live monitor", () => {
  it("LM-01 AN-01 AN-09 each event moves its payment, and the counters match the dots", () => {
    const s = show();
    expect(s.url).toBe("/api/events");
    expect(screen.getByText("Live")).toHaveClass("connection-live");
    act(() => {
      s.send({ payment_id: "pay_01JHX4C2Q8", type: "payment.submitted.to.bank", station: "bank", status: "SUBMITTED" });
      s.send({ payment_id: "pay_01JHX4BZ7T", type: "payment.submitted.to.bank", station: "bank", status: "SUBMITTED" });
    });
    tick();
    expect(dots("Bank")).toHaveLength(2);
    expect(screen.getByLabelText("2 at Bank")).toHaveTextContent("2");
    act(() => s.send({ payment_id: "pay_01JHX4C2Q8", type: "bank.accepted", station: "bank", status: "SENT" }));
    act(() => s.send({ payment_id: "pay_01JHX4C2Q8", type: "iburaq.sent", station: "iburaq", status: "SENT" }));
    tick();
    expect(dots("Bank")).toHaveLength(1);
    expect(dots("iBURAQ")[0]).toHaveAccessibleName("pay_…C2Q8, 87.50 ILS, In progress");
    expect(screen.getByLabelText("1 at iBURAQ")).toHaveTextContent("1");
    expect(document.body.textContent).not.toContain("pay_01JHX4C2Q8");
  });

  it("AN-05 a dot is a button that opens the payment", () => {
    const s = show();
    act(() => s.send({ payment_id: "pay_01JHX4C2Q8", type: "bank.accepted", station: "bank", status: "SENT" }));
    tick();
    fireEvent.click(dots("Bank")[0]!);
    expect(window.location.pathname).toBe("/transactions/pay_01JHX4C2Q8");
  });

  it("LM-03 paused events wait and play in order on resume; slow motion stretches them", () => {
    const s = show();
    fireEvent.click(screen.getByRole("button", { name: "Pause" }));
    act(() => s.send({ payment_id: "pay_A", type: "bank.accepted", station: "bank", status: "SENT" }));
    tick(5000);
    expect(dots("Bank")).toHaveLength(0);
    expect(screen.getByText("Paused: 1 events waiting")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Resume" }));
    tick();
    expect(dots("Bank")).toHaveLength(1);

    // At 0.25x, an event 100 ms after the switch shows 400 ms after it, not at once.
    fireEvent.change(screen.getByLabelText("Speed"), { target: { value: "0.25" } });
    tick(100);
    act(() => s.send({ payment_id: "pay_B", type: "bank.accepted", station: "bank", status: "SENT" }));
    tick(250);
    expect(dots("Bank")).toHaveLength(1);
    tick(250);
    expect(dots("Bank")).toHaveLength(2);
  });

  it("LM-04 completed payments fade after 3 seconds; failures stay until acknowledged", () => {
    const s = show();
    act(() => {
      s.send({ payment_id: "pay_DONE", type: "iburaq.accepted", station: "iburaq", status: "CREDITED" });
      s.send({ payment_id: "pay_FAIL", type: "payment.declined", station: "bank", status: "DECLINED", reason_code: "AM04" });
    });
    tick();
    expect(dots("Merchant's bank")).toHaveLength(1);
    tick(3000);
    expect(dots("Merchant's bank")).toHaveLength(0);
    tick(60_000);
    expect(dots("Bank")[0]).toHaveAccessibleName("pay_FAIL, 87.50 ILS, Failed");
    const attention = screen.getByRole("region", { name: "Needs attention" });
    expect(attention).toHaveTextContent("AM04");
    fireEvent.click(within(attention).getByRole("button", { name: "Acknowledge pay_FAIL" }));
    expect(dots("Bank")).toHaveLength(0);
    expect(screen.getByText("pay_FAIL acknowledged")).toBeInTheDocument();
  });

  it("LM-02 filters apply at once, in the page", () => {
    const s = show();
    act(() => {
      s.send({ payment_id: "pay_A", type: "bank.accepted", station: "bank", status: "SENT" });
      s.send({ payment_id: "pay_B", type: "bank.accepted", station: "bank", status: "SENT", merchant_id: "mer_002", amount: "1250.00" });
    });
    tick();
    fireEvent.change(screen.getByLabelText("Merchant"), { target: { value: "mer_002" } });
    expect(dots("Bank")).toHaveLength(1);
    expect(screen.getByLabelText("1 at Bank")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Clear" }));
    fireEvent.change(screen.getByLabelText("Amount to"), { target: { value: "100.00" } });
    expect(dots("Bank")[0]).toHaveAccessibleName("pay_A, 87.50 ILS, In progress");
  });

  it("LM-05 the gauges show payments per second now and the peak", () => {
    const s = show();
    act(() => {
      for (let i = 0; i < 20; i++) s.send({ payment_id: `pay_${i}`, type: "bank.accepted", station: "bank", status: "SENT" });
    });
    tick();
    const now = screen.getByText("Payments per second now").nextElementSibling;
    const peak = screen.getByText("Peak since you opened this page").nextElementSibling;
    expect(now).toHaveTextContent("2.0");
    tick(11_000);
    expect(now).toHaveTextContent("0.0");
    expect(peak).toHaveTextContent("2.0");
  });

  it("AN-06 above 200 payments the stations show counts by state", () => {
    const s = show();
    act(() => {
      for (let i = 0; i < 201; i++) s.send({ payment_id: `pay_${i}`, type: "bank.accepted", station: "bank", status: i < 3 ? "DECLINED" : "SENT" });
    });
    tick();
    expect(screen.getByText(/More than 200 payments/)).toBeInTheDocument();
    expect(document.querySelectorAll(".live-dot")).toHaveLength(0);
    expect(screen.getByLabelText("201 at Bank")).toBeInTheDocument();
    const band = document.querySelector(".band.state-in_progress")!;
    expect(band).toHaveTextContent("198");
  });

  it("AN-08 with reduced motion the monitor is a table, and nothing moves", () => {
    mockMatchMedia(true);
    const s = show();
    act(() => s.send({ payment_id: "pay_01JHX4C2Q8", type: "bank.accepted", station: "bank", status: "SENT" }));
    tick();
    expect(document.querySelectorAll(".live-dot")).toHaveLength(0);
    const table = screen.getByRole("table", { name: "Payments on screen" });
    expect(within(table).getAllByRole("row")[1]).toHaveTextContent(/^pay_…C2Q8Bank In progress87\.50\sILS$/);
  });

  it("LM-01 a reset clears the screen; a dropped stream says so while it reconnects", () => {
    const s = show();
    act(() => s.send({ payment_id: "pay_A", type: "bank.accepted", station: "bank", status: "SENT" }));
    tick();
    act(() => s.emit("reset"));
    expect(dots("Bank")).toHaveLength(0);
    act(() => {
      s.readyState = 0;
      s.onerror?.();
    });
    expect(screen.getByText(/The live stream dropped/)).toBeInTheDocument();
    act(() => {
      s.readyState = 2;
      s.onerror?.();
    });
    expect(screen.getByText(/not available for your session/)).toBeInTheDocument();
  });
});
