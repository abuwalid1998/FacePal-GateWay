// Notes on a payment (TX-07, ADR-0081): who sees them, correcting for 15 minutes, and a file's rules.
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Me } from "../src/api";
import { PaymentNotes } from "../src/components/PaymentNotes";

const me = { user_id: "u_ops", csrf_token: "csrf-1" } as Me;
const old = { id: "note_1", author_id: "u_sup", author_name: "Rami", text: "Shop called", created_at: "2027-01-13T08:00:00Z", file: { name: "letter.pdf", size: 9, sha256: "ab" } };
const mine = { id: "note_2", author_id: "u_ops", text: "Frist look", created_at: "2027-01-13T09:00:00Z", editable_until: "2027-01-13T09:15:00Z" };
let posts: { path: string; key: string | null; body: Record<string, unknown> }[];
let list: { status: number; body: unknown };
let answer: { status: number; body: unknown };

beforeEach(() => {
  posts = [];
  list = { status: 200, body: { items: [old, mine] } };
  answer = { status: 201, body: { ...mine, id: "note_3", text: "New one" } };
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    if (init?.method === "POST") posts.push({ path: input, key: new Headers(init.headers).get("Idempotency-Key"), body: JSON.parse(String(init.body)) as Record<string, unknown> });
    const a = init?.method === "POST" ? answer : list;
    return new Response(JSON.stringify(a.body), { status: a.status, headers: { "Content-Type": "application/json" } });
  });
});
afterEach(() => vi.unstubAllGlobals());

const show = () => render(<PaymentNotes me={me} paymentId="pay_A" />);

describe("payment notes", () => {
  it("TX-07 a role that may not read notes sees no section at all", async () => {
    list = { status: 403, body: { code: "NOT_PERMITTED" } };
    const { container } = show();
    await new Promise((r) => setTimeout(r, 20));
    expect(container).toBeEmptyDOMElement();
  });

  it("TX-07 only the author's fresh note can be corrected", async () => {
    answer = { status: 200, body: { ...mine, text: "First look", edited_at: "2027-01-13T09:05:00Z" } };
    show();
    const items = await screen.findAllByRole("listitem");
    expect(within(items[0]!).queryByRole("button", { name: /Correct/ })).toBeNull();
    await userEvent.click(within(items[1]!).getByRole("button", { name: /Correct \(until/ }));
    const box = screen.getByRole("textbox", { name: "Note" });
    await userEvent.clear(box);
    await userEvent.type(box, "First look");
    await userEvent.click(screen.getByRole("button", { name: "Save correction" }));
    expect(await screen.findByText("First look")).toBeInTheDocument();
    expect(screen.getByText(/Corrected/)).toBeInTheDocument();
    expect(posts[0]).toMatchObject({ path: "/api/payments/pay_A/notes/note_2/edit", body: { text: "First look" } });
  });

  it("TX-07 a note goes with a text file, and a card number is refused in words", async () => {
    show();
    await userEvent.click(await screen.findByRole("button", { name: "Add a note" }));
    await userEvent.type(screen.getByRole("textbox", { name: "Note" }), "New one");
    await userEvent.upload(screen.getByLabelText(/^File/), new File(["hello"], "a.txt", { type: "text/plain" }));
    answer = { status: 400, body: { code: "CARD_NUMBER" } };
    await userEvent.click(screen.getByRole("button", { name: "Save note" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("This holds a card number");
    answer = { status: 201, body: { ...mine, id: "note_3", text: "New one" } };
    await userEvent.click(screen.getByRole("button", { name: "Save note" }));
    await waitFor(() => expect(screen.getAllByRole("listitem")).toHaveLength(3));
    expect(posts[0]!.body).toEqual({ text: "New one", file_name: "a.txt", file: "aGVsbG8=" });
    expect(posts[1]!.key).toBe(posts[0]!.key);
  });

  it("TX-07 a picture is never sent", async () => {
    show();
    await userEvent.click(await screen.findByRole("button", { name: "Add a note" }));
    await userEvent.type(screen.getByRole("textbox", { name: "Note" }), "See picture");
    const input = screen.getByLabelText(/^File/);
    await userEvent.upload(input, new File(["x"], "face.jpg", { type: "image/jpeg" }), { applyAccept: false });
    await userEvent.click(screen.getByRole("button", { name: "Save note" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("Pictures are not accepted");
    expect(posts).toHaveLength(0);
  });
});
