package com.nexa.api.edge.problem;

import com.nexa.api.edge.http.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Comparator;

public final class ApiProblemDetailFactory {
	private ApiProblemDetailFactory() {
	}

	public static ProblemDetail create(HttpStatusCode status, ApiErrorCode code, String detail, HttpServletRequest request) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
		problem.setType(URI.create("urn:nexa:error:" + code.name().toLowerCase().replace('_', '-')));
		problem.setTitle(title(code));
		problem.setInstance(URI.create(request.getRequestURI()));
		problem.setProperty("code", code.name());
		problem.setProperty("correlationId", correlationId(request));
		problem.setProperty("category", category(code));
		problem.setProperty("retryable", retryable(code));
		Object trace = request.getAttribute(com.nexa.api.edge.http.TraceIdFilter.ATTRIBUTE_NAME);
		if (trace instanceof String traceId) problem.setProperty("traceId", traceId);
		return problem;
	}

	public static void addValidationErrors(ProblemDetail problem, List<Map<String, String>> errors) {
		problem.setProperty("errors", errors.stream().sorted(Comparator.comparing((Map<String, String> value) -> value.get("field")).thenComparing(value -> value.get("message"))).toList());
	}

	public static String correlationId(HttpServletRequest request) {
		Object attribute = request.getAttribute(CorrelationIdFilter.ATTRIBUTE_NAME);
		return attribute instanceof String value && CorrelationIdFilter.isValid(value) ? value : "unknown";
	}

	private static String title(ApiErrorCode code) {
		return switch (code) {
			case VALIDATION_ERROR -> "Validation error";
			case INVALID_REQUEST -> "Invalid request";
			case RESOURCE_NOT_FOUND -> "Resource not found";
			case METHOD_NOT_ALLOWED -> "Method not allowed";
			case UNAUTHORIZED -> "Authentication required";
			case FORBIDDEN -> "Access denied";
			case AUTHENTICATION_REQUIRED -> "Authentication required";
			case AUTHENTICATION_FAILED -> "Authentication failed";
			case ACCESS_TOKEN_INVALID -> "Access token invalid";
			case AUTHENTICATION_THROTTLED -> "Authentication throttled";
			case REFRESH_SESSION_INVALID -> "Refresh session invalid";
			case ACCESS_CONTEXT_INVALID -> "Access context invalid";
			case WORKSPACE_ACCESS_DENIED -> "Workspace access denied";
			case SURFACE_ACCESS_DENIED -> "Surface access denied";
			case PERMISSION_DENIED -> "Permission denied";
			case ORIGIN_NOT_ALLOWED -> "Origin not allowed";
			case CATALOG_ITEM_NOT_FOUND -> "Catalog item not found";
			case CATALOG_CATEGORY_NOT_FOUND -> "Catalog category not found";
			case CATALOG_BRAND_NOT_FOUND -> "Catalog brand not found";
			case CATALOG_PRODUCT_NOT_FOUND -> "Catalog product not found";
			case CATALOG_PRICE_NOT_FOUND -> "Catalog price not found";
			case CATALOG_PROMOTION_NOT_FOUND -> "Catalog promotion not found";
			case CATALOG_CATEGORY_CYCLE -> "Catalog category cycle";
			case CATALOG_PRICE_OVERLAP -> "Catalog price overlap";
			case CATALOG_CURRENCY_MISMATCH -> "Catalog currency mismatch";
			case CATALOG_CONFLICT -> "Catalog conflict";
			case PROMOTION_LIFECYCLE_INVALID -> "Promotion lifecycle invalid";
			case INVALID_CATALOG_QUERY -> "Invalid catalog query";
			case ORGANIZATION_NOT_FOUND -> "Organization not found";
			case WORKSPACE_NOT_FOUND -> "Workspace not found";
			case MEMBERSHIP_NOT_FOUND -> "Membership not found";
			case MEMBERSHIP_REVOKED -> "Membership revoked";
			case LAST_ACTIVE_OWNER_REQUIRED -> "Last active owner required";
			case LAST_USABLE_ADMINISTRATIVE_WORKSPACE_REQUIRED -> "Last usable administrative workspace required";
			case WORKSPACE_SLUG_CONFLICT -> "Workspace slug conflict";
				case ROLE_TRANSITION_NOT_ALLOWED -> "Role transition not allowed";
				case ROLE_DEFINITION_NOT_FOUND -> "Role definition not found";
				case ROLE_DEFINITION_DUPLICATE -> "Role definition duplicate";
				case ROLE_DEFINITION_IMMUTABLE -> "Role definition immutable";
				case ROLE_DEFINITION_ASSIGNMENTS_ACTIVE -> "Role definition has active assignments";
				case ROLE_DEFINITION_STORAGE_UNAVAILABLE -> "Role definition storage unavailable";
			case CONCURRENCY_CONFLICT -> "Concurrency conflict";
			case INVALID_TRANSITION -> "Invalid transition";
			case PRECONDITION_REQUIRED -> "Precondition required";
			case PRECONDITION_FAILED -> "Precondition failed";
			case DATA_INTEGRITY_CONFLICT -> "Data integrity conflict";
			case CLIENT_ACCOUNT_NOT_FOUND -> "Client account not found";
			case CLIENT_ACCOUNT_CODE_CONFLICT -> "Client account code conflict";
			case CLIENT_ACCOUNT_TAX_ID_CONFLICT -> "Client account tax identifier conflict";
			case BUYER_MEMBERSHIP_ALREADY_ASSIGNED -> "Buyer membership already assigned";
				case PURCHASE_REQUEST_NOT_FOUND -> "Purchase request not found";
				case PURCHASE_REQUEST_TRANSITION_INVALID -> "Purchase request transition invalid";
				case PURCHASE_REQUEST_ALREADY_CONVERTED -> "Purchase request already converted";
			case PURCHASE_REQUEST_LINE_INVALID -> "Purchase request line invalid";
					case PURCHASE_REQUEST_CLIENT_SCOPE_INVALID -> "Purchase request client scope invalid";
					case PURCHASE_REQUEST_EXPIRED -> "Purchase request expired";
					case PURCHASE_REQUEST_NOT_CONFIRMABLE -> "Purchase request is not confirmable";
					case COMMERCIAL_POLICY_CHANGED -> "Commercial policy changed";
					case INSUFFICIENT_CREDIT -> "Insufficient credit";
					case CREDIT_LIMIT_BELOW_USED -> "Credit limit below current exposure";
					case CREDIT_ACCOUNT_CLOSED -> "Credit account is inactive";
					case PAYMENT_REQUIRED -> "Payment required";
				case IDEMPOTENCY_KEY_REQUIRED -> "Idempotency key required";
				case IDEMPOTENCY_PAYLOAD_CONFLICT -> "Idempotency payload conflict";
				case SALES_ORDER_NOT_FOUND -> "Sales order not found";
				case SALES_ORDER_PAYMENT_PENDING -> "Payment under review";
				case SALES_ORDER_TRANSITION_INVALID -> "Sales order transition invalid";
				case SALES_ORDER_REJECTION_REASON_REQUIRED -> "Sales order rejection reason required";
				case SALES_ORDER_INVALID -> "Sales order invalid";
				case CHANGE_FEED_CAPACITY -> "Change feed capacity unavailable";
				case CHANGE_FEED_CONNECTION_LIMIT -> "Change feed connection limit";
				case WAREHOUSE_NOT_FOUND -> "Warehouse not found";
				case WAREHOUSE_SELECTION_UNAVAILABLE -> "Warehouse selection unavailable";
				case STORAGE_ZONE_NOT_FOUND -> "Storage zone not found";
				case INVENTORY_LOT_NOT_FOUND -> "Inventory lot not found";
				case INVENTORY_LOT_NOT_ALLOCATABLE -> "Inventory lot is not allocatable";
				case INVENTORY_UNIT_MISMATCH -> "Inventory unit mismatch";
					case INSUFFICIENT_AVAILABLE_STOCK -> "Insufficient available stock";
					case INSUFFICIENT_SELLABLE_AVAILABILITY -> "Insufficient sellable availability";
				case INVENTORY_SAFETY_STOCK_NOT_FOUND -> "Safety stock policy not found";
				case INVENTORY_SAFETY_STOCK_PROTECTED -> "Safety stock is protected";
				case INVENTORY_TRANSFER_NOT_FOUND -> "Inventory transfer not found";
				case INVENTORY_TRANSFER_SOURCE_REQUIRED -> "Transfer source is required";
				case INVENTORY_TRANSFER_SINGLE_LOT_REQUIRED -> "Transfer requires a single source lot";
				case INVENTORY_SHORTAGE -> "Inventory shortage";
				case INVENTORY_RESERVATION_NOT_FOUND -> "Inventory reservation not found";
				case INVENTORY_RESERVATION_ALREADY_EXISTS -> "Inventory reservation already exists";
				case INVENTORY_RESERVATION_TRANSITION_INVALID -> "Inventory reservation transition invalid";
					case INVENTORY_RESERVATION_EXPIRED -> "Inventory reservation expired";
					case PHYSICAL_SCAN_REFERENCE_REQUIRED -> "Physical scan reference required";
					case WRONG_SKU -> "Scanned SKU does not match allocation";
					case WRONG_LOT -> "Scanned lot does not match allocation";
					case WRONG_WAREHOUSE -> "Scanned warehouse does not match allocation";
					case WRONG_UNIT -> "Scanned unit does not match allocation";
					case NOT_ALLOCATED -> "Physical line is not allocated";
					case EXPIRED -> "Inventory lot is expired";
					case QUARANTINED -> "Inventory lot is quarantined";
					case NON_SELLABLE -> "Inventory lot is not sellable";
					case INSUFFICIENT_ALLOCATED_QUANTITY -> "Allocated quantity is insufficient";
					case STALE_ALLOCATION -> "Physical allocation is stale";
					case OVERRIDE_NOT_ALLOWED -> "FEFO override is not allowed";
				case FULFILLMENT_CANDIDATE_NOT_ELIGIBLE -> "Fulfillment candidate not eligible";
				case DISPATCH_READINESS_CANDIDATE_NOT_FOUND -> "Dispatch readiness candidate not found";
				case DISPATCH_ALREADY_EXISTS -> "Dispatch already exists";
				case RESERVATION_NOT_FOUND -> "Reservation not found";
				case RESERVATION_NOT_READY -> "Reservation is not ready";
					case RESPONSIBLE_MEMBERSHIP_INVALID -> "Responsible membership is invalid";
					case OPERATIONAL_SETTINGS_NOT_FOUND -> "Operational settings not found";
					case INVALID_INVENTORY_SORT -> "Invalid inventory sort";
				case PROFILE_INVALID -> "Profile invalid";
				case PROFILE_VERSION_CONFLICT -> "Profile version conflict";
				case PASSWORD_POLICY_INVALID -> "Password policy invalid";
				case PASSWORD_CHANGE_FAILED -> "Password change failed";
				case PASSWORD_REUSE_NOT_ALLOWED -> "Password reuse not allowed";
				case RESET_INVALID -> "Password reset invalid";
				case RESET_RATE_LIMITED -> "Password reset rate limited";
				case REQUEST_RATE_LIMITED -> "Request rate limited";
				case PUBLIC_CONTACT_RATE_LIMITED -> "Public contact request rate limited";
				case REGISTRATION_INVALID -> "Organization registration invalid";
				case REGISTRATION_SLUG_CONFLICT -> "Organization workspace slug conflict";
				case FOUNDER_EMAIL_INCOMPATIBLE -> "Founder email is already used by an incompatible membership";
				case REGISTRATION_NOT_PENDING -> "Organization registration is not pending";
				case DRAFT_NOT_FOUND -> "Organization onboarding draft not found";
				case DRAFT_NOT_EDITABLE -> "Organization onboarding draft is not editable";
				case DRAFT_STEP_INVALID -> "Organization onboarding step is invalid";
				case DRAFT_INCOMPLETE -> "Organization onboarding draft is incomplete";
				case DRAFT_TERMS_REQUIRED -> "Organization onboarding terms are required";
				case DRAFT_SECRET_FIELD_NOT_ALLOWED -> "Secrets are not allowed in onboarding drafts";
				case DRAFT_REFERENCE_METADATA_ONLY -> "Commercial setup accepts reference metadata only";
				case DRAFT_VERSION_CONFLICT -> "Organization onboarding draft version conflict";
				case INVITATION_INVALID -> "Invitation invalid or expired";
				case INVITATION_CONFLICT -> "Invitation conflict";
				case CUSTOM_FIELD_CONFLICT -> "Custom field conflict";
				case SYSTEM_OPERATOR_REQUIRED -> "System operator authorization required";
			case REJECTION_REASON_REQUIRED -> "Rejection reason required";
			case EXTERNAL_TEMPORARY_FAILURE -> "External service temporarily unavailable";
			case EXTERNAL_TIMEOUT -> "External service timed out";
			case TECHNICAL_CAPABILITY_UNAVAILABLE -> "Technical capability unavailable";
			case STORAGE_UNAVAILABLE -> "Storage unavailable";
					case SCANNER_UNAVAILABLE -> "Malware scanner unavailable";
					case DELIVERY_NOT_COMPLETED -> "Delivery outcome must be recorded before buyer receipt";
					case DELIVERY_HANDOFF_REQUEST_INVALID -> "Delivery handoff request is invalid";
					case DELIVERY_HANDOFF_NOT_ACTIVE -> "Delivery handoff is not active";
					case DELIVERY_HANDOFF_DRIVER_NOT_ASSIGNED -> "Driver is not assigned to this delivery";
					case DELIVERY_HANDOFF_POD_SEALED -> "Delivery proof of delivery is already sealed";
					case DELIVERY_HANDOFF_TOKEN_INVALID -> "Delivery handoff token is invalid";
					case DELIVERY_HANDOFF_EXPIRED -> "Delivery handoff token has expired";
					case DELIVERY_ATTEMPT_NOT_FOUND -> "Delivery attempt not found";
					case BUYER_ONLY_OPERATION -> "Buyer operation required";
					case BUYER_RELATIONSHIP_NOT_FOUND -> "Buyer relationship not found";
					case BUYER_RECEIPT_DECISION_INVALID -> "Buyer receipt decision is invalid";
					case BUYER_RECEIPT_QUANTITY_INVALID -> "Buyer receipt quantity is invalid";
					case BUYER_RECEIPT_REASON_REQUIRED -> "Buyer receipt reason is required";
					case BUYER_RECEIPT_ALREADY_RECORDED -> "Buyer receipt has already been recorded";
					case PUSH_NATIVE_CLIENT_REQUIRED -> "Native client header is required";
					case PUSH_INSTALLATION_INVALID -> "Push installation is invalid";
					case PUSH_PLATFORM_INVALID -> "Push platform is invalid";
					case PUSH_TOKEN_INVALID -> "Push provider token is invalid";
					case PUSH_SUBSCRIPTION_NOT_FOUND -> "Push subscription not found";
					case PUSH_SUBSCRIPTION_CONFLICT -> "Push subscription conflict";
				case INTERNAL_ERROR -> "Internal server error";
				default -> "Fulfillment or delivery operation rejected";
			};
	}

	private static boolean retryable(ApiErrorCode code) {
		return switch (code) {
			case AUTHENTICATION_THROTTLED, RESET_RATE_LIMITED, REQUEST_RATE_LIMITED, PUBLIC_CONTACT_RATE_LIMITED,
				EXTERNAL_TEMPORARY_FAILURE, EXTERNAL_TIMEOUT, STORAGE_UNAVAILABLE, SCANNER_UNAVAILABLE -> true;
			default -> false;
		};
	}

	private static String category(ApiErrorCode code) {
		return switch (code) {
			case AUTHENTICATION_REQUIRED, AUTHENTICATION_FAILED, ACCESS_TOKEN_INVALID,
				AUTHENTICATION_THROTTLED, REFRESH_SESSION_INVALID -> "AUTHENTICATION";
			case FORBIDDEN, WORKSPACE_ACCESS_DENIED, SURFACE_ACCESS_DENIED, PERMISSION_DENIED,
				ORIGIN_NOT_ALLOWED, SYSTEM_OPERATOR_REQUIRED -> "AUTHORIZATION";
				case CONCURRENCY_CONFLICT, PRECONDITION_FAILED, STALE_ALLOCATION -> "CONCURRENCY";
			case DATA_INTEGRITY_CONFLICT, CREDIT_LIMIT_BELOW_USED, CREDIT_ACCOUNT_CLOSED -> "BUSINESS_CONFLICT";
			case PRECONDITION_REQUIRED -> "PRECONDITION";
			case RESET_RATE_LIMITED, REQUEST_RATE_LIMITED, PUBLIC_CONTACT_RATE_LIMITED -> "RATE_LIMIT";
			case EXTERNAL_TEMPORARY_FAILURE, EXTERNAL_TIMEOUT -> "EXTERNAL";
			case TECHNICAL_CAPABILITY_UNAVAILABLE -> "TECHNICAL";
			case STORAGE_UNAVAILABLE -> "STORAGE";
			case SCANNER_UNAVAILABLE -> "SCANNER";
			case INTERNAL_ERROR -> "INTERNAL";
			default -> "CLIENT_ERROR";
		};
	}
}
