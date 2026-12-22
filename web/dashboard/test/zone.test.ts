import { afterEach, describe, expect, it } from "vitest";
import { ZONE, dateTime, isoToLocal, localToIso, setZone } from "../src/format";
import { zones } from "../src/reports";

// AD-07: the bank's zone rules every time shown and typed, wherever the device is.
describe("the bank's time zone", () => {
  afterEach(() => setZone(undefined));

  it("AD-07 a form's time is read on the bank's clock and shown on it again", () => {
    expect(localToIso("2027-01-13T08:00")).toBe("2027-01-13T06:00:00.000Z");
    expect(isoToLocal("2027-01-13T06:00:00.000Z")).toBe("2027-01-13T08:00");
    setZone("America/New_York");
    expect(localToIso("2027-01-13T08:00")).toBe("2027-01-13T13:00:00.000Z");
    expect(isoToLocal("2027-07-13T12:00:00Z")).toBe("2027-07-13T08:00");
    expect(dateTime("2027-01-13T13:00:00Z", "en-GB")).toBe("13/01/2027, 08:00:00");
    expect(zones()).toEqual(["America/New_York", "UTC"]);
  });

  it("AD-07 the hours a clock change skips or repeats", () => {
    setZone("America/New_York");
    expect(localToIso("2027-03-14T01:59")).toBe("2027-03-14T06:59:00.000Z");
    expect(localToIso("2027-03-14T02:30")).toBe("2027-03-14T07:30:00.000Z"); // skipped: 03:30 in summer time
    expect(localToIso("2027-03-14T03:00")).toBe("2027-03-14T07:00:00.000Z");
    expect(localToIso("2027-11-07T01:30")).toBe("2027-11-07T05:30:00.000Z"); // twice: the first
    expect(localToIso("2027-11-07T02:00")).toBe("2027-11-07T07:00:00.000Z");
  });

  it("AD-07 what is not a time, and a zone this browser does not know", () => {
    expect(localToIso("13/01/2027")).toBeNull();
    expect(localToIso("")).toBeNull();
    expect(isoToLocal(undefined)).toBe("");
    expect(isoToLocal("soon")).toBe("");
    setZone("Mars/Olympus");
    expect(ZONE).toBe("Asia/Hebron");
    setZone("UTC");
    expect(zones()).toEqual(["UTC"]);
  });
});
