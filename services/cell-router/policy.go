package main

// allowed says which caller classes may call an operation. Defaults per API, then exceptions.
//
//	payment-v1: bank connectors and terminals (mTLS) for everything; banks with OAuth for
//	            everything except the approval; the phone only reads a request and submits its
//	            approval. Merchants use merchant-v1 instead.
//	merchant-v1: merchants (OAuth, merchant clients) and terminals (mTLS).
//	gateway-v1: the dashboard BFF only (OAuth).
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
			// Approvals come from the phone; bank results only from the bank's connector, whose
			// HSM-held certificate is the bank's word that money moved (ADR-0019).
			return op.ID != "submitApproval" && op.ID != "submitBankResult"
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
