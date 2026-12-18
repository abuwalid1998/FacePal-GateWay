// Package iso20022 holds the subset of pacs.008, pacs.002, pacs.028, camt.056 and camt.029 that
// FacePal's simulators and connector exchange (contracts/iso20022/README.md). It is not a full
// ISO 20022 library: elements FacePal does not use are dropped on parse.
package iso20022

import (
	"encoding/xml"
	"fmt"
	"time"
)

// Namespaces of the message versions in use.
const (
	NSPacs008 = "urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08"
	NSPacs002 = "urn:iso:std:iso:20022:tech:xsd:pacs.002.001.10"
	NSPacs028 = "urn:iso:std:iso:20022:tech:xsd:pacs.028.001.03"
	NSCamt056 = "urn:iso:std:iso:20022:tech:xsd:camt.056.001.08"
	NSCamt029 = "urn:iso:std:iso:20022:tech:xsd:camt.029.001.09"
)

// Transaction statuses in pacs.002.
const (
	StatusAccepted = "ACSC"
	StatusRejected = "RJCT"
	StatusPending  = "PDNG"
)

// Amount is an amount with its currency attribute. Value stays a decimal string.
type Amount struct {
	Ccy   string `xml:"Ccy,attr"`
	Value string `xml:",chardata"`
}

type agent struct {
	BICFI string `xml:"FinInstnId>BICFI"`
}

type account struct {
	IBAN string `xml:"Id>IBAN"`
}

// CreditTransfer is the FacePal view of a pacs.008 with one transaction.
type CreditTransfer struct {
	MsgID        string
	Created      time.Time
	EndToEndID   string
	TxID         string
	Amount       Amount
	DebtorName   string
	DebtorIBAN   string
	DebtorBIC    string
	CreditorName string
	CreditorIBAN string
	CreditorBIC  string
	Remittance   string
}

type pacs008Doc struct {
	XMLName xml.Name `xml:"Document"`
	Xmlns   string   `xml:"xmlns,attr"`
	Msg     struct {
		GrpHdr struct {
			MsgID    string `xml:"MsgId"`
			CreDtTm  string `xml:"CreDtTm"`
			NbOfTxs  string `xml:"NbOfTxs"`
			SttlmMtd string `xml:"SttlmInf>SttlmMtd"`
		} `xml:"GrpHdr"`
		Tx struct {
			EndToEndID string  `xml:"PmtId>EndToEndId"`
			TxID       string  `xml:"PmtId>TxId"`
			Amt        Amount  `xml:"IntrBkSttlmAmt"`
			SttlmDt    string  `xml:"IntrBkSttlmDt"`
			DbtrNm     string  `xml:"Dbtr>Nm"`
			DbtrAcct   account `xml:"DbtrAcct"`
			DbtrAgt    agent   `xml:"DbtrAgt"`
			CdtrAgt    agent   `xml:"CdtrAgt"`
			CdtrNm     string  `xml:"Cdtr>Nm"`
			CdtrAcct   account `xml:"CdtrAcct"`
			Purp       string  `xml:"Purp>Cd"`
			Ustrd      string  `xml:"RmtInf>Ustrd"`
		} `xml:"CdtTrfTxInf"`
	} `xml:"FIToFICstmrCdtTrf"`
}

// MarshalPacs008 renders a pacs.008.
func MarshalPacs008(ct CreditTransfer) ([]byte, error) {
	var d pacs008Doc
	d.Xmlns = NSPacs008
	d.Msg.GrpHdr.MsgID = ct.MsgID
	d.Msg.GrpHdr.CreDtTm = ct.Created.UTC().Format(time.RFC3339)
	d.Msg.GrpHdr.NbOfTxs = "1"
	d.Msg.GrpHdr.SttlmMtd = "CLRG"
	t := &d.Msg.Tx
	t.EndToEndID, t.TxID, t.Amt = ct.EndToEndID, ct.TxID, ct.Amount
	t.SttlmDt = ct.Created.UTC().Format("2006-01-02")
	t.DbtrNm, t.DbtrAcct.IBAN, t.DbtrAgt.BICFI = ct.DebtorName, ct.DebtorIBAN, ct.DebtorBIC
	t.CdtrNm, t.CdtrAcct.IBAN, t.CdtrAgt.BICFI = ct.CreditorName, ct.CreditorIBAN, ct.CreditorBIC
	t.Purp, t.Ustrd = "GDDS", ct.Remittance
	return marshal(d)
}

// ParsePacs008 reads a pacs.008.
func ParsePacs008(b []byte) (CreditTransfer, error) {
	var d pacs008Doc
	if err := unmarshal(b, NSPacs008, &d, &d.Xmlns); err != nil {
		return CreditTransfer{}, err
	}
	created, _ := time.Parse(time.RFC3339, d.Msg.GrpHdr.CreDtTm)
	t := d.Msg.Tx
	if t.EndToEndID == "" || t.Amt.Value == "" || t.Amt.Ccy == "" {
		return CreditTransfer{}, fmt.Errorf("pacs.008: missing end-to-end ID or amount")
	}
	return CreditTransfer{
		MsgID: d.Msg.GrpHdr.MsgID, Created: created, EndToEndID: t.EndToEndID, TxID: t.TxID, Amount: t.Amt,
		DebtorName: t.DbtrNm, DebtorIBAN: t.DbtrAcct.IBAN, DebtorBIC: t.DbtrAgt.BICFI,
		CreditorName: t.CdtrNm, CreditorIBAN: t.CdtrAcct.IBAN, CreditorBIC: t.CdtrAgt.BICFI, Remittance: t.Ustrd,
	}, nil
}

// StatusReport is the FacePal view of a pacs.002 with one transaction.
type StatusReport struct {
	MsgID      string
	Created    time.Time
	EndToEndID string
	TxID       string
	Status     string
	Reason     string
}

type pacs002Doc struct {
	XMLName xml.Name `xml:"Document"`
	Xmlns   string   `xml:"xmlns,attr"`
	Msg     struct {
		MsgID   string `xml:"GrpHdr>MsgId"`
		CreDtTm string `xml:"GrpHdr>CreDtTm"`
		Tx      struct {
			E2E    string `xml:"OrgnlEndToEndId"`
			TxID   string `xml:"OrgnlTxId"`
			Sts    string `xml:"TxSts"`
			Reason string `xml:"StsRsnInf>Rsn>Cd,omitempty"`
		} `xml:"TxInfAndSts"`
	} `xml:"FIToFIPmtStsRpt"`
}

// MarshalPacs002 renders a pacs.002.
func MarshalPacs002(r StatusReport) ([]byte, error) {
	var d pacs002Doc
	d.Xmlns = NSPacs002
	d.Msg.MsgID, d.Msg.CreDtTm = r.MsgID, r.Created.UTC().Format(time.RFC3339)
	d.Msg.Tx.E2E, d.Msg.Tx.TxID, d.Msg.Tx.Sts, d.Msg.Tx.Reason = r.EndToEndID, r.TxID, r.Status, r.Reason
	return marshal(d)
}

// ParsePacs002 reads a pacs.002.
func ParsePacs002(b []byte) (StatusReport, error) {
	var d pacs002Doc
	if err := unmarshal(b, NSPacs002, &d, &d.Xmlns); err != nil {
		return StatusReport{}, err
	}
	created, _ := time.Parse(time.RFC3339, d.Msg.CreDtTm)
	switch d.Msg.Tx.Sts {
	case StatusAccepted, StatusRejected, StatusPending:
	default:
		return StatusReport{}, fmt.Errorf("pacs.002: unknown status %q", d.Msg.Tx.Sts)
	}
	return StatusReport{MsgID: d.Msg.MsgID, Created: created, EndToEndID: d.Msg.Tx.E2E, TxID: d.Msg.Tx.TxID,
		Status: d.Msg.Tx.Sts, Reason: d.Msg.Tx.Reason}, nil
}

// StatusRequest is a pacs.028.
type StatusRequest struct {
	MsgID      string
	Created    time.Time
	EndToEndID string
	TxID       string
}

type pacs028Doc struct {
	XMLName xml.Name `xml:"Document"`
	Xmlns   string   `xml:"xmlns,attr"`
	Msg     struct {
		MsgID   string `xml:"GrpHdr>MsgId"`
		CreDtTm string `xml:"GrpHdr>CreDtTm"`
		E2E     string `xml:"TxInf>OrgnlEndToEndId"`
		TxID    string `xml:"TxInf>OrgnlTxId"`
	} `xml:"FIToFIPmtStsReq"`
}

// MarshalPacs028 renders a pacs.028.
func MarshalPacs028(r StatusRequest) ([]byte, error) {
	var d pacs028Doc
	d.Xmlns = NSPacs028
	d.Msg.MsgID, d.Msg.CreDtTm, d.Msg.E2E, d.Msg.TxID = r.MsgID, r.Created.UTC().Format(time.RFC3339), r.EndToEndID, r.TxID
	return marshal(d)
}

// ParsePacs028 reads a pacs.028.
func ParsePacs028(b []byte) (StatusRequest, error) {
	var d pacs028Doc
	if err := unmarshal(b, NSPacs028, &d, &d.Xmlns); err != nil {
		return StatusRequest{}, err
	}
	if d.Msg.E2E == "" {
		return StatusRequest{}, fmt.Errorf("pacs.028: missing original end-to-end ID")
	}
	created, _ := time.Parse(time.RFC3339, d.Msg.CreDtTm)
	return StatusRequest{MsgID: d.Msg.MsgID, Created: created, EndToEndID: d.Msg.E2E, TxID: d.Msg.TxID}, nil
}

// RecallRequest is a camt.056.
type RecallRequest struct {
	ID         string
	EndToEndID string
	TxID       string
	Amount     Amount
	Reason     string
}

type camt056Doc struct {
	XMLName xml.Name `xml:"Document"`
	Xmlns   string   `xml:"xmlns,attr"`
	Msg     struct {
		ID      string `xml:"Assgnmt>Id"`
		CreDtTm string `xml:"Assgnmt>CreDtTm"`
		Tx      struct {
			E2E    string `xml:"OrgnlEndToEndId"`
			TxID   string `xml:"OrgnlTxId"`
			Amt    Amount `xml:"OrgnlIntrBkSttlmAmt"`
			Reason string `xml:"CxlRsnInf>Rsn>Cd"`
		} `xml:"Undrlyg>TxInf"`
	} `xml:"FIToFIPmtCxlReq"`
}

// ParseCamt056 reads a camt.056.
func ParseCamt056(b []byte) (RecallRequest, error) {
	var d camt056Doc
	if err := unmarshal(b, NSCamt056, &d, &d.Xmlns); err != nil {
		return RecallRequest{}, err
	}
	t := d.Msg.Tx
	return RecallRequest{ID: d.Msg.ID, EndToEndID: t.E2E, TxID: t.TxID, Amount: t.Amt, Reason: t.Reason}, nil
}

// MarshalCamt056 renders a camt.056.
func MarshalCamt056(r RecallRequest, created time.Time) ([]byte, error) {
	var d camt056Doc
	d.Xmlns = NSCamt056
	d.Msg.ID, d.Msg.CreDtTm = r.ID, created.UTC().Format(time.RFC3339)
	d.Msg.Tx.E2E, d.Msg.Tx.TxID, d.Msg.Tx.Amt, d.Msg.Tx.Reason = r.EndToEndID, r.TxID, r.Amount, r.Reason
	return marshal(d)
}

// RecallAnswer is a camt.029.
type RecallAnswer struct {
	ID         string
	RecallID   string
	EndToEndID string
	Status     string // ACCR or RJCR
	Reason     string // RJCR only: CxlStsRsnInf/Rsn/Cd, e.g. CUST (the merchant refused) or NOAS
}

type camt029Doc struct {
	XMLName xml.Name `xml:"Document"`
	Xmlns   string   `xml:"xmlns,attr"`
	Msg     struct {
		ID      string `xml:"Assgnmt>Id"`
		CreDtTm string `xml:"Assgnmt>CreDtTm"`
		Tx      struct {
			RecallID string `xml:"CxlStsId"`
			E2E      string `xml:"OrgnlEndToEndId"`
			Sts      string `xml:"TxCxlSts"`
			Reason   string `xml:"CxlStsRsnInf>Rsn>Cd,omitempty"`
		} `xml:"CxlDtls>TxInfAndSts"`
	} `xml:"RsltnOfInvstgtn"`
}

// ParseCamt029 reads a camt.029.
func ParseCamt029(b []byte) (RecallAnswer, error) {
	var d camt029Doc
	if err := unmarshal(b, NSCamt029, &d, &d.Xmlns); err != nil {
		return RecallAnswer{}, err
	}
	return RecallAnswer{ID: d.Msg.ID, RecallID: d.Msg.Tx.RecallID, EndToEndID: d.Msg.Tx.E2E, Status: d.Msg.Tx.Sts, Reason: d.Msg.Tx.Reason}, nil
}

// MarshalCamt029 renders a camt.029.
func MarshalCamt029(a RecallAnswer, created time.Time) ([]byte, error) {
	var d camt029Doc
	d.Xmlns = NSCamt029
	d.Msg.ID, d.Msg.CreDtTm = a.ID, created.UTC().Format(time.RFC3339)
	d.Msg.Tx.RecallID, d.Msg.Tx.E2E, d.Msg.Tx.Sts, d.Msg.Tx.Reason = a.RecallID, a.EndToEndID, a.Status, a.Reason
	return marshal(d)
}

func marshal(v any) ([]byte, error) {
	b, err := xml.MarshalIndent(v, "", "  ")
	if err != nil {
		return nil, err
	}
	return append([]byte(xml.Header), b...), nil
}

func unmarshal(b []byte, ns string, v any, gotNS *string) error {
	if err := xml.Unmarshal(b, v); err != nil {
		return fmt.Errorf("iso20022: %w", err)
	}
	if *gotNS != ns {
		return fmt.Errorf("iso20022: expected namespace %s, got %q", ns, *gotNS)
	}
	return nil
}
