package main

// allowed says which caller classes may call an operation. Defaults per API, then exceptions.
//
//	payment-v1: bank connectors and terminals (mTLS) for everything; banks with OAuth for
//	            everything except the approval, bank results and reconciliation files; the
//	            phone only reads a request and submits its approval. Merchants use merchant-v1.
//	merchant-v1: merchants (OAuth, merchant clients) and terminals (mTLS).
//	gateway-v1: the dashboard BFF only (OAuth).
var connectorOnly = map[string]bool{
	"submitBankResult": true, "createReconciliationFile": true, "uploadReconciliationFilePart": true,
	"completeReconciliationFile": true,
}

func allowed(api string, op *Op, caller string) bool {
	if op.Public {
		return true
	}
	switch api {
	case "payment-v1":
		switch caller {
		case CallerMTLS:
			return true
		case CallerOAuth:
			// Approvals come from the phone; bank results and reconciliation files only from the
			// bank's connector, whose HSM-held certificate is the bank's word that money moved
			// (ADR-0019, ADR-0035).
			return op.ID != "submitApproval" && !connectorOnly[op.ID]
		case CallerPhone:
			return op.ID == "getPaymentRequest" || op.ID == "submitApproval"
		}
	case "merchant-v1":
		return caller == CallerMerchant || caller == CallerMTLS
	case "gateway-v1":
		return caller == CallerOAuth
	}
	return false
}
