import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { MessageTrail, SignatureEvidence } from "../src/components/PaymentProof";

let asked: string[];
let answer: { status: number; body: unknown };

beforeEach(() => {
  asked = [];
  vi.stubGlobal("fetch", async (url: string | URL) => {
    asked.push(new URL(String(url), "http://localhost").pathname);
    return new Response(JSON.stringify(answer.body), { status: answer.status, headers: { "Content-Type": "application/json" } });
  });
});
afterEach(() => vi.unstubAllGlobals());

const XML = "<Document>\n\t<Nm>Rana &amp; Sons</Nm></Document>";
const trail = {
  items: [
    { type: "pacs.008", direction: "sent", timestamp: "2027-01-12T08:00:00Z", raw_xml: XML, formatted: { Document: { Nm: "Rana & Sons", Ref: ["A1", "A2"] } } },
    { type: "pacs.002", direction: "received", timestamp: "2027-01-12T08:00:02Z", status_code: "ACSC", formatted: { Document: { TxSts: "ACSC" } } },
  ],
  masked: false,
};
const evidence = {
  key_id: "key-1", device_id: "dev_01", signature_valid: true, differs: [], attestation: "passed", checked_at: "2027-01-12T09:00:00Z",
  challenge: { amount: "87.50", currency: "ILS", merchant_name: "Coffee Corner", step_up: false, signed_at: "2027-01-12T07:59:58Z" }, masked: false,
};

describe("payment detail: message trail", () => {
  it("TX-05 asks the bank only when someone opens the trail, and shows each message formatted and as the bank's own XML", async () => {
    answer = { status: 200, body: trail };
    render(<MessageTrail paymentId="pay_1" />);
    expect(asked).toEqual([]);
    await userEvent.click(screen.getByRole("button", { name: "Show the messages" }));
    expect(await screen.findByText("pacs.008")).toBeInTheDocument();
    expect(asked).toEqual(["/api/payments/pay_1/messages"]);
    expect(screen.getByText("Rana & Sons")).toBeInTheDocument();
    expect(screen.getByText("A2")).toBeInTheDocument();
    await userEvent.click(screen.getAllByRole("button", { name: "Original XML", hidden: true })[0]!);
    expect(screen.getByLabelText("pacs.008 XML").textContent).toBe(XML);
  });

  it("TX-05 says the original is hidden from a role without customer data, and offers no XML", async () => {
    answer = { status: 200, body: { items: trail.items.map(({ raw_xml: _, ...m }) => m), masked: true } };
    render(<MessageTrail paymentId="pay_1" />);
    await userEvent.click(screen.getByRole("button", { name: "Show the messages" }));
    expect(await screen.findByText(/names, accounts and the original XML are hidden/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Original XML", hidden: true })).toBeNull();
  });

  it("TX-05 says why there is nothing to show, and lets the reader ask again", async () => {
    answer = { status: 503, body: { code: "BANK_UNAVAILABLE" } };
    render(<MessageTrail paymentId="pay_1" />);
    await userEvent.click(screen.getByRole("button", { name: "Show the messages" }));
    expect(await screen.findByText(/connector did not answer/)).toBeInTheDocument();
    answer = { status: 200, body: { items: [], masked: false } };
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText(/exchanged no ISO 20022 messages/)).toBeInTheDocument();
  });
});

describe("payment detail: signature evidence", () => {
  const open = async (body: unknown, status = 200) => {
    answer = { status, body };
    render(<SignatureEvidence paymentId="pay_1" />);
    await userEvent.click(screen.getByRole("button", { name: "Check the signature" }));
  };

  it("TX-06 shows a valid signature with what was signed", async () => {
    await open(evidence);
    expect(await screen.findByText(/Signature valid/)).toHaveClass("valid");
    expect(screen.getByText("Coffee Corner")).toBeInTheDocument();
    expect(screen.queryByText(/no longer says/)).toBeNull();
  });

  it("TX-06 shows Signature invalid in red, and names the fields that differ", async () => {
    await open({ ...evidence, signature_valid: false, differs: ["amount", "merchant_id"] });
    expect(await screen.findByText(/Signature invalid/)).toHaveClass("invalid");
    expect(screen.getByText(/Different now: Amount, Merchant$/)).toBeInTheDocument();
  });

  it("TX-06 never calls a signature invalid because its key is gone, or because none was kept", async () => {
    const { signature_valid: _, ...unknown } = evidence;
    await open(unknown);
    expect(await screen.findByText(/no longer registered/)).toBeInTheDocument();
    expect(screen.queryByText(/Signature invalid/)).toBeNull();
  });

  it("TX-06 explains a payment from before approvals were kept", async () => {
    await open({ code: "EVIDENCE_NOT_KEPT" }, 404);
    expect(await screen.findByText(/No signed approval is kept/)).toBeInTheDocument();
  });
});
