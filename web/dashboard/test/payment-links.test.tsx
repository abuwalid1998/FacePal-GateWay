import { render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import type { PaymentDetail } from "../src/api";
import { PaymentLinks, daysLeft } from "../src/components/PaymentLinks";
import { I18nContext, i18n } from "../src/i18n";

const NOW = Date.parse("2027-01-12T10:00:00Z");

const credited: PaymentDetail = {
  id: "pay_01JHX4C2Q8",
  status: "CREDITED",
  amount: "1250.00",
  currency: "ILS",
  created_at: "2027-01-11T09:00:00Z",
  funding_source_type: "account",
  masked: false,
} as PaymentDetail;

describe("payment detail: recalls, retries and refunds", () => {
  it("RS-06 counts a part day as a day and nothing once the window has passed", () => {
    expect(daysLeft("2027-01-14T09:00:00Z", NOW)).toBe(2);
    expect(daysLeft("2027-01-12T10:00:01Z", NOW)).toBe(1);
    expect(daysLeft("2027-01-12T10:00:00Z", NOW)).toBe(0);
    expect(daysLeft("not a date", NOW)).toBe(0);
  });

  it("RS-06 shows the days left to recall a credited payment", () => {
    render(<PaymentLinks payment={{ ...credited, recall_until: "2027-01-14T09:00:00Z" }} now={NOW} />);
    expect(screen.getByText(/Days left to recall: 2, until/)).toBeInTheDocument();
    expect(screen.queryByText(/recall window has passed/)).not.toBeInTheDocument();
  });

  it("RS-06 RS-07 suggests a refund once the 3-day window has passed, but not for a card payment", () => {
    const { unmount } = render(<PaymentLinks payment={credited} now={NOW} />);
    expect(screen.getByText("The 3-day recall window has passed. Request a refund instead.")).toBeInTheDocument();
    unmount();
    const { container } = render(<PaymentLinks payment={{ ...credited, funding_source_type: "card_token" }} now={NOW} />);
    expect(container).toBeEmptyDOMElement();
  });

  it("EX-02 shows until when a technical reject may be retried", () => {
    render(<PaymentLinks payment={{ ...credited, status: "REJECTED", retry_until: "2027-01-12T10:25:00Z" }} now={NOW} />);
    expect(screen.getByText(/A retry is possible until/)).toBeInTheDocument();
  });

  it("RS-06 RS-07 lists the recalls with their reason and answer, and the refunds with formatted amounts", () => {
    render(
      <PaymentLinks
        payment={{
          ...credited,
          status: "REFUNDED",
          recalls: [
            { id: "rcl_01", status: "REJECTED", reason_code: "CUST", answer_code: "CUST", requested_at: "2027-01-12T08:00:00Z" },
            { id: "rcl_02", status: "ACCEPTED", reason_code: "DUPL", requested_at: "2027-01-12T09:00:00Z" },
          ],
          refunds: [{ id: "rfd_01", status: "COMPLETED", amount: "1234567.50", currency: "ILS" }],
        }}
        now={NOW}
      />,
    );
    const recalls = screen.getByRole("table", { name: "Recalls" });
    expect(within(recalls).getByText("Duplicate payment")).toBeInTheDocument();
    expect(within(recalls).getByText("Money returned")).toBeInTheDocument();
    expect(within(recalls).getByText("Refused")).toBeInTheDocument();
    expect(within(recalls).getByText("CUST")).toBeInTheDocument();
    const refunds = screen.getByRole("table", { name: "Refunds" });
    expect(within(refunds).getByText(/1,234,567\.50/)).toBeInTheDocument();
    expect(within(refunds).getByText("Completed")).toBeInTheDocument();
  });

  it("CM-01 speaks Arabic", () => {
    render(
      <I18nContext.Provider value={i18n("ar")}>
        <PaymentLinks payment={{ ...credited, recalls: [{ id: "rcl_02", status: "REQUESTED", reason_code: "FRAD" }] }} now={NOW} />
      </I18nContext.Provider>,
    );
    expect(screen.getByText("بانتظار الرد")).toBeInTheDocument();
    expect(screen.getByText("احتيال")).toBeInTheDocument();
  });

  it("renders nothing for a payment with no window, recall or refund", () => {
    const { container } = render(<PaymentLinks payment={{ ...credited, status: "SENT" }} now={NOW} />);
    expect(container).toBeEmptyDOMElement();
  });
});
