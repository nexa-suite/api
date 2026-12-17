package com.nexa.api.salescommitment.infrastructure.purchaserequestdraft;

import com.nexa.api.salescommitment.application.port.PurchaseRequestDraftPort;
import com.nexa.api.salescommitment.application.policy.BuyerDeliveryLeadBusinessPolicy;
import com.nexa.api.salescommitment.application.port.CommercialCommitmentPort;
import com.nexa.api.salescommitment.application.publicapi.MapRoutingPort;
import com.nexa.api.catalogcommercialpolicy.application.publicapi.SellableSkuQuery;
import com.nexa.api.catalogcommercialpolicy.application.publicapi.CustomerTermsQuery;
import com.nexa.api.catalogcommercialpolicy.application.publicapi.CustomerTermsQuery.CustomerTermsSnapshot;
import com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAccountQuery;
import com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAddressQuery;
import com.nexa.api.customerbuyerrelationships.contract.CustomerAddressReference;
import com.nexa.api.creditreceivables.application.publicapi.CreditExposureQuery;
import com.nexa.api.creditreceivables.application.publicapi.CreditExposureQuery.CreditExposureSnapshot;
import com.nexa.api.inventoryavailability.application.publicapi.WarehouseSelectionQuery;
import com.nexa.api.inventoryavailability.application.publicapi.WarehouseOperationException;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestDraftConcurrencyException;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestDraftInvariantException;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestDraftWarehouseSelectionUnavailableException;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestDraftDestinationNotGeocodedException;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestDraftInvariantException;
import com.nexa.api.salescommitment.application.purchaserequestdraft.model.PurchaseRequestDraftModels;
import com.nexa.api.customerbuyerrelationships.contract.Address;
import com.nexa.api.salescommitment.domain.model.delivery.DeliveryAddressSnapshot;
import com.nexa.api.salescommitment.domain.model.delivery.RouteSnapshot;
import com.nexa.api.salescommitment.domain.model.delivery.WarehouseSnapshot;
import com.nexa.api.salescommitment.domain.model.purchaserequestdraft.PurchaseRequestDraft;
import com.nexa.api.salescommitment.domain.model.purchaserequestdraft.PurchaseRequestDraftStatus;
import com.nexa.api.shared.application.port.out.CanonicalOutboxPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.PermissionKey;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Persistence adapter for draft readiness, pricing, destination and warehouse snapshots. */
@Profile("!test")
@Repository
public class PurchaseRequestDraftService implements PurchaseRequestDraftPort {
    private static final String SCHEMA = "1.0";
    private static final BuyerDeliveryLeadBusinessPolicy DELIVERY_LEAD_POLICY = new BuyerDeliveryLeadBusinessPolicy();
    private final JdbcTemplate jdbc;
    private final CanonicalOutboxPort canonicalOutbox;
    private final ObjectMapper objectMapper;
    private final CommercialCommitmentPort commitments;
    private final MapRoutingPort maps;
    private final CustomerAccountQuery customers;
    private final CustomerTermsQuery customerTerms;
    private final CustomerAddressQuery addresses;
    private final CreditExposureQuery creditExposure;
    private final SellableSkuQuery sellableSkus;
    private final WarehouseSelectionQuery warehouses;
    private final boolean walletTenderEnabled;
    private final Clock clock;

    @Autowired
    public PurchaseRequestDraftService(JdbcTemplate jdbc, ObjectMapper objectMapper,
                                       CommercialCommitmentPort commitments, MapRoutingPort maps,
                                       CustomerAccountQuery customers, CustomerTermsQuery customerTerms,
                                       CustomerAddressQuery addresses,
                                       CreditExposureQuery creditExposure, SellableSkuQuery sellableSkus,
                                       WarehouseSelectionQuery warehouses, CanonicalOutboxPort canonicalOutbox) {
        this(jdbc, objectMapper, commitments, maps, customers, customerTerms, addresses, creditExposure,
                sellableSkus, warehouses, canonicalOutbox, false, Clock.systemUTC());
    }

    /** Tenant composition opts in only after every local dependency is bound to this JDBC session. */
    public PurchaseRequestDraftService(JdbcTemplate jdbc, ObjectMapper objectMapper,
                                       CommercialCommitmentPort commitments, MapRoutingPort maps,
                                       CustomerAccountQuery customers, CustomerAddressQuery addresses,
                                       CreditExposureQuery creditExposure, SellableSkuQuery sellableSkus,
                                       WarehouseSelectionQuery warehouses, CanonicalOutboxPort canonicalOutbox,
                                       boolean walletTenderEnabled) {
        this(jdbc, objectMapper, commitments, maps, customers, customerTerms(customers), addresses,
                creditExposure, sellableSkus, warehouses, canonicalOutbox, walletTenderEnabled,
                Clock.systemUTC());
    }

    public PurchaseRequestDraftService(JdbcTemplate jdbc, ObjectMapper objectMapper,
                                       CommercialCommitmentPort commitments, MapRoutingPort maps,
                                       CustomerAccountQuery customers, CustomerTermsQuery customerTerms,
                                       CustomerAddressQuery addresses,
                                       CreditExposureQuery creditExposure, SellableSkuQuery sellableSkus,
                                       WarehouseSelectionQuery warehouses, CanonicalOutboxPort canonicalOutbox,
                                       boolean walletTenderEnabled, Clock clock) {
        this.jdbc = jdbc;
        this.canonicalOutbox = canonicalOutbox;
        this.objectMapper = objectMapper;
        this.commitments = commitments;
        this.maps = maps == null ? new com.nexa.api.salescommitment.infrastructure.maps.LocalDeterministicMapAdapter() : maps;
        this.customers = customers;
        this.customerTerms = customerTerms;
        this.addresses = addresses;
        this.creditExposure = creditExposure;
        this.sellableSkus = sellableSkus;
        this.warehouses = warehouses;
        this.walletTenderEnabled = walletTenderEnabled;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public PurchaseRequestDraftService(JdbcTemplate jdbc, ObjectMapper objectMapper,
                                       CommercialCommitmentPort commitments, MapRoutingPort maps,
                                       CustomerAccountQuery customers, CustomerAddressQuery addresses,
                                       CreditExposureQuery creditExposure, SellableSkuQuery sellableSkus,
                                       WarehouseSelectionQuery warehouses, CanonicalOutboxPort canonicalOutbox,
                                       boolean walletTenderEnabled, Clock clock) {
        this(jdbc, objectMapper, commitments, maps, customers, customerTerms(customers), addresses,
                creditExposure, sellableSkus, warehouses, canonicalOutbox, walletTenderEnabled, clock);
    }

    private static CustomerTermsQuery customerTerms(CustomerAccountQuery customers) {
        return customers instanceof CustomerTermsQuery terms ? terms : null;
    }

    @Transactional
    public PurchaseRequestDraftModels.DraftView create(CurrentAccessContext context, UUID clientAccountId, LocalDate requestedDeliveryDate) {
        buyerWrite(context);
        if (clientAccountId == null || requestedDeliveryDate == null) throw new IllegalArgumentException("Client account and delivery date are required");
        DELIVERY_LEAD_POLICY.validate(requestedDeliveryDate, clock);
        requireBuyerClient(context, clientAccountId);
        Instant now = Instant.now();
        UUID id = UUID.randomUUID();
        jdbc.update("insert into sales.purchase_request_draft (id,tenant_id,workspace_id,buyer_membership_id,client_account_id,status,requested_delivery_date,version,snapshot_schema_version,created_at,updated_at) values (?,?,?,?,?,'DRAFT',?,0,?,?,?)",
                id, tenant(context), workspace(context), context.membershipId().value(), clientAccountId, requestedDeliveryDate, SCHEMA, Timestamp.from(now), Timestamp.from(now));
        return get(context, id);
    }

    @Transactional(readOnly = true)
    public PurchaseRequestDraftModels.DraftPage list(CurrentAccessContext context, int page, int size) {
        buyerRead(context);
        if (page < 0 || size < 1 || size > 100) throw new IllegalArgumentException("Draft page is invalid");
        UUID clientAccountId = customers.findBuyerReference(tenant(context).toString(), workspace(context).toString(),
                        context.membershipId().value().toString())
                .filter(com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAccountReference::active)
                .map(reference -> UUID.fromString(reference.id()))
                .orElseThrow(() -> new AccessDeniedException("Active Buyer relationship is required"));
        long total = jdbc.queryForObject("select count(*) from sales.purchase_request_draft d "
                        + "where d.tenant_id=? and d.workspace_id=? and d.buyer_membership_id=? and d.client_account_id=? "
                        + "and d.status<>'SUBMITTED'", Long.class,
                tenant(context), workspace(context), context.membershipId().value(), clientAccountId);
        List<PurchaseRequestDraftModels.DraftSummaryView> items = jdbc.query("select d.id,d.status,d.version,d.requested_delivery_date, "
                        + "(select count(*) from sales.purchase_request_draft_line l where l.tenant_id=d.tenant_id and l.workspace_id=d.workspace_id and l.draft_id=d.id) line_count, "
                        + "d.created_at,d.updated_at from sales.purchase_request_draft d "
                        + "where d.tenant_id=? and d.workspace_id=? and d.buyer_membership_id=? and d.client_account_id=? "
                        + "and d.status<>'SUBMITTED' "
                        + "order by d.updated_at desc,d.id asc limit ? offset ?",
                (rs, row) -> new PurchaseRequestDraftModels.DraftSummaryView(rs.getObject("id", UUID.class).toString(),
                        rs.getString("status"), rs.getLong("version"), rs.getObject("requested_delivery_date", LocalDate.class),
                        rs.getInt("line_count"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant()),
                tenant(context), workspace(context), context.membershipId().value(), clientAccountId, size, (long) page * size);
        int totalPages = total == 0 ? 0 : Math.toIntExact((total + size - 1) / size);
        return new PurchaseRequestDraftModels.DraftPage(items, page, size, total, totalPages);
    }

    @Transactional(readOnly = true)
    public PurchaseRequestDraftModels.DraftView get(CurrentAccessContext context, UUID draftId) {
        return readDraft(context, draftId, true);
    }

    private PurchaseRequestDraftModels.DraftView readDraft(CurrentAccessContext context, UUID draftId,
                                                            boolean refreshCredit) {
        buyerRead(context);
        DraftRow row = jdbc.query("select id,client_account_id,buyer_membership_id,status,version,requested_delivery_date,payment_preference,credit_result,route_provider,created_at,updated_at,submitted_at from sales.purchase_request_draft where tenant_id=? and workspace_id=? and id=? and buyer_membership_id=?",
                (rs, n) -> new DraftRow(rs.getObject("id", UUID.class), rs.getObject("client_account_id", UUID.class), rs.getObject("buyer_membership_id", UUID.class), rs.getString("status"), rs.getLong("version"), rs.getObject("requested_delivery_date", LocalDate.class), rs.getString("payment_preference"), rs.getString("credit_result"), rs.getString("route_provider"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(), rs.getTimestamp("submitted_at") == null ? null : rs.getTimestamp("submitted_at").toInstant()), tenant(context), workspace(context), draftId, context.membershipId().value()).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("Purchase request draft not found"));
        requireBuyerClient(context, row.clientAccountId);
        List<PurchaseRequestDraftModels.LineView> lines = readLines(context, draftId);
        String credit = row.creditResult;
        if (refreshCredit && !"SUBMITTED".equals(row.status) && "CREDIT_LINE".equals(row.paymentPreference)) {
            credit = currentCredit(context, row.clientAccountId, lines);
        }
        PurchaseRequestDraftModels.DestinationView destination = jdbc.query("select address_id,address_snapshot::text,snapshot_schema_version from sales.purchase_request_draft_destination where tenant_id=? and workspace_id=? and draft_id=?", (rs, n) -> new PurchaseRequestDraftModels.DestinationView(rs.getObject("address_id", UUID.class).toString(), rs.getString("address_snapshot"), rs.getString("snapshot_schema_version")), tenant(context), workspace(context), draftId).stream().findFirst().orElse(null);
        PurchaseRequestDraftModels.RouteView route = jdbc.query("select provider,estimated,route_snapshot::text,snapshot_schema_version,calculated_at from sales.purchase_request_draft_route where tenant_id=? and workspace_id=? and draft_id=?", (rs, n) -> new PurchaseRequestDraftModels.RouteView(rs.getString("provider"), rs.getBoolean("estimated"), rs.getString("route_snapshot"), rs.getString("snapshot_schema_version"), rs.getTimestamp("calculated_at").toInstant()), tenant(context), workspace(context), draftId).stream().findFirst().orElse(null);
        PurchaseRequestDraftModels.WarehouseSelectionView selection = jdbc.query("select warehouse_id,selection_snapshot::text,snapshot_schema_version,selected_at from sales.purchase_request_draft_warehouse_selection where tenant_id=? and workspace_id=? and draft_id=?", (rs, n) -> new PurchaseRequestDraftModels.WarehouseSelectionView(rs.getObject("warehouse_id", UUID.class).toString(), rs.getString("selection_snapshot"), rs.getString("snapshot_schema_version"), rs.getTimestamp("selected_at").toInstant()), tenant(context), workspace(context), draftId).stream().findFirst().orElse(null);
        return new PurchaseRequestDraftModels.DraftView(row.id.toString(), row.clientAccountId.toString(), row.buyerMembershipId.toString(), row.status, row.version, row.requestedDeliveryDate, row.paymentPreference, credit, row.routeProvider, lines, destination, route, selection, row.createdAt, row.updatedAt, row.submittedAt);
    }

    @Transactional
    public PurchaseRequestDraftModels.DraftView replaceLines(CurrentAccessContext context, UUID draftId, long expectedVersion, List<PurchaseRequestDraftPort.LineCommand> commands) {
        buyerWrite(context);
        DraftRow draft = mutable(context, draftId, expectedVersion);
        if (commands == null || commands.isEmpty() || commands.size() > 100) throw new IllegalArgumentException("At least one SKU line is required");
        if (commands.stream().anyMatch(command -> command == null || command.skuId() == null || command.quantity() == null || command.quantity().signum() <= 0)) throw new IllegalArgumentException("Draft SKU line is invalid");
        Set<UUID> skuIds = new HashSet<>();
        commands.forEach(command -> { if (!skuIds.add(command.skuId())) throw new IllegalArgumentException("Draft cannot contain duplicate SKU lines"); });
        Map<UUID, BigDecimal> requestedQuantities = commands.stream().collect(
                java.util.stream.Collectors.toUnmodifiableMap(PurchaseRequestDraftPort.LineCommand::skuId,
                        PurchaseRequestDraftPort.LineCommand::quantity));
        Map<UUID, PriceRow> prices = new HashMap<>();
        sellableSkus.findActive(tenant(context), workspace(context), draft.clientAccountId(), requestedQuantities)
                .forEach((skuId, sku) -> prices.put(skuId, new PriceRow(sku.skuId(), sku.familyId(), sku.familyCode(),
                        sku.skuCode(), sku.presentation(), sku.basePrice(), sku.price(), sku.discountAmount(),
                        sku.currency(), sku.pricingAsOf())));
        if (prices.size() != skuIds.size()) throw new IllegalArgumentException("SKU is not active or has no serviceable price");
        jdbc.update("delete from sales.purchase_request_draft_line where tenant_id=? and workspace_id=? and draft_id=?", tenant(context), workspace(context), draftId);
        clearRouteSnapshots(context, draftId);
        Instant now = Instant.now();
        String insertLineSql = "insert into sales.purchase_request_draft_line (id,tenant_id,workspace_id,draft_id,sku_id,sku_code_snapshot,presentation_snapshot,quantity,unit,base_unit_price,effective_unit_price,discount_amount,currency,promotion_references,notes,created_at,updated_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,'[]'::jsonb,?,?,?)";
        jdbc.batchUpdate(insertLineSql, commands, commands.size(), (ps, command) -> {
            PriceRow price = prices.get(command.skuId());
            ps.setObject(1, UUID.randomUUID()); ps.setObject(2, tenant(context)); ps.setObject(3, workspace(context)); ps.setObject(4, draftId);
            ps.setObject(5, command.skuId()); ps.setString(6, price.skuCode()); ps.setString(7, price.presentation()); ps.setBigDecimal(8, command.quantity());
            ps.setString(9, command.unit() == null || command.unit().isBlank() ? "UNIT" : command.unit()); ps.setBigDecimal(10, price.baseAmount()); ps.setBigDecimal(11, price.effectiveAmount()); ps.setBigDecimal(12, price.discountAmount()); ps.setString(13, price.currency()); ps.setString(14, command.notes()); ps.setTimestamp(15, Timestamp.from(now)); ps.setTimestamp(16, Timestamp.from(now));
        });
        updateStatus(context, draftId, draft.version, true, hasDestination(draftId, context), false, hasCommercial(draft));
        return get(context, draftId);
    }

    @Transactional
    public PurchaseRequestDraftModels.DraftView setDestination(CurrentAccessContext context, UUID draftId, long expectedVersion, UUID addressId) {
        buyerWrite(context);
        DraftRow draft = mutable(context, draftId, expectedVersion);
        if (addressId == null) throw new IllegalArgumentException("Address id is required");
        CustomerAddressReference reference = addresses.findBuyerReference(tenant(context).toString(), workspace(context).toString(),
                        context.membershipId().value().toString(), addressId.toString())
                .filter(value -> value.id().equals(addressId.toString()))
                .orElseThrow(() -> new IllegalArgumentException("Address is not active for client account"));
        Address address = reference.address();
        Map<String, Object> addressMap = new LinkedHashMap<>();
        addressMap.put("schemaVersion", SCHEMA); addressMap.put("addressId", reference.id()); addressMap.put("recipient", address.recipientName());
        addressMap.put("phone", nullSafe(address.recipientPhone())); addressMap.put("roadType", nullSafe(address.roadType())); addressMap.put("street", nullSafe(address.streetName())); addressMap.put("number", nullSafe(address.streetNumber())); addressMap.put("interior", nullSafe(address.interior()));
        addressMap.put("department", nullSafe(address.departmentCode())); addressMap.put("province", nullSafe(address.provinceCode())); addressMap.put("district", nullSafe(address.districtCode())); addressMap.put("postalCode", nullSafe(address.postalCode())); addressMap.put("reference", nullSafe(address.reference()));
        addressMap.put("receivingInstructions", nullSafe(address.receivingInstructions())); addressMap.put("receivingHours", nullSafe(address.receivingHours())); addressMap.put("latitude", address.latitude() == null ? "" : address.latitude()); addressMap.put("longitude", address.longitude() == null ? "" : address.longitude()); addressMap.put("placeId", nullSafe(address.placeId())); addressMap.put("source", nullSafe(address.source()));
        String snapshot = json(addressMap);
        Instant now = Instant.now();
        jdbc.update("insert into sales.purchase_request_draft_destination (draft_id,tenant_id,workspace_id,address_id,address_snapshot,snapshot_schema_version,updated_at) values (?,?,?,?,?::jsonb,?,?) on conflict (draft_id) do update set address_id=excluded.address_id,address_snapshot=excluded.address_snapshot,snapshot_schema_version=excluded.snapshot_schema_version,updated_at=excluded.updated_at", draftId, tenant(context), workspace(context), addressId, snapshot, SCHEMA, Timestamp.from(now));
        clearRouteSnapshots(context, draftId);
        updateStatus(context, draftId, draft.version, hasLines(draftId, context), true, false, false);
        return get(context, draftId);
    }

    @Transactional
    public PurchaseRequestDraftModels.DraftView previewRoute(CurrentAccessContext context, UUID draftId, long expectedVersion, String provider) {
        buyerWrite(context);
        DraftRow draft = mutable(context, draftId, expectedVersion);
        UUID destinationId = jdbc.query("select address_id from sales.purchase_request_draft_destination where tenant_id=? and workspace_id=? and draft_id=?", (rs, n) -> rs.getObject(1, UUID.class), tenant(context), workspace(context), draftId).stream().findFirst().orElseThrow(() -> new IllegalStateException("Destination must be complete before route preview"));
        CustomerAddressReference destination = addresses.findBuyerReference(tenant(context).toString(), workspace(context).toString(),
                        context.membershipId().value().toString(), destinationId.toString())
                .orElseThrow(() -> new IllegalStateException("Destination must remain active before route preview"));
        if (destination.address().latitude() == null || destination.address().longitude() == null) throw new PurchaseRequestDraftDestinationNotGeocodedException();
        WarehouseRow warehouse = selectWarehouse(context, draftId);
        Instant now = Instant.now();
        DeliveryAddressSnapshot addressSnapshot = new DeliveryAddressSnapshot(destination.id(), "Delivery destination", destination.address(), true);
        WarehouseSnapshot warehouseSnapshot = warehouseSnapshot(warehouse, now);
        RouteSnapshot routeSnapshot = maps.preview(new MapRoutingPort.MapRouteRequest(warehouseSnapshot, addressSnapshot));
        String routeProvider = routeSnapshot.provider();
        String route = json(routeSnapshot(routeSnapshot, warehouse.id));
        String selection = json(warehouseSelection(warehouse, now, routeSnapshot));
        jdbc.update("insert into sales.purchase_request_draft_route (draft_id,tenant_id,workspace_id,provider,estimated,route_snapshot,snapshot_schema_version,calculated_at) values (?,?,?,?,?,?::jsonb,?,?) on conflict (draft_id) do update set provider=excluded.provider,estimated=excluded.estimated,route_snapshot=excluded.route_snapshot,snapshot_schema_version=excluded.snapshot_schema_version,calculated_at=excluded.calculated_at", draftId, tenant(context), workspace(context), routeProvider, !"GOOGLE".equals(routeProvider), route, SCHEMA, Timestamp.from(now));
        jdbc.update("insert into sales.purchase_request_draft_warehouse_selection (draft_id,tenant_id,workspace_id,warehouse_id,selection_snapshot,snapshot_schema_version,selected_at) values (?,?,?,?,?::jsonb,?,?) on conflict (draft_id) do update set warehouse_id=excluded.warehouse_id,selection_snapshot=excluded.selection_snapshot,snapshot_schema_version=excluded.snapshot_schema_version,selected_at=excluded.selected_at", draftId, tenant(context), workspace(context), warehouse.id, selection, SCHEMA, Timestamp.from(now));
        updateStatus(context, draftId, draft.version, hasLines(draftId, context), true, true, hasCommercial(draft));
        return get(context, draftId);
    }

    @Transactional
    public PurchaseRequestDraftModels.DraftView setPreferences(CurrentAccessContext context, UUID draftId, long expectedVersion, String paymentPreference, LocalDate requestedDeliveryDate) {
        buyerWrite(context);
        DraftRow draft = mutable(context, draftId, expectedVersion);
        String normalizedPayment = paymentPreference == null ? null : paymentPreference.trim().toUpperCase(java.util.Locale.ROOT);
        if ("WALLET".equals(normalizedPayment)) requireWalletTenderEnabled();
        if (normalizedPayment == null || !Set.of("CREDIT_LINE", "BANK_TRANSFER", "CARD_STRIPE", "CASH", "CASH_ON_DELIVERY", "WALLET").contains(normalizedPayment)) throw new IllegalArgumentException("Payment preference is invalid");
        if (requestedDeliveryDate == null) throw new IllegalArgumentException("Requested delivery date is required");
        DELIVERY_LEAD_POLICY.validate(requestedDeliveryDate, clock);
        String credit = "CREDIT_LINE".equals(normalizedPayment)
                ? currentCredit(context, draft.clientAccountId, readLines(context, draftId)) : "NOT_APPLICABLE";
        jdbc.update("update sales.purchase_request_draft set payment_preference=?,requested_delivery_date=?,credit_result=?,version=version+1,updated_at=current_timestamp where tenant_id=? and workspace_id=? and id=? and version=?", normalizedPayment, requestedDeliveryDate, credit, tenant(context), workspace(context), draftId, expectedVersion);
        updateStatus(context, draftId, expectedVersion + 1, hasLines(draftId, context), hasDestination(draftId, context), hasRoute(draftId, context), true);
        return readDraft(context, draftId, false);
    }

    @Transactional(readOnly = true)
    public PurchaseRequestDraftModels.ReviewView review(CurrentAccessContext context, UUID draftId) {
        return reviewDraft(context, draftId, true);
    }

    private PurchaseRequestDraftModels.ReviewView reviewDraft(CurrentAccessContext context, UUID draftId,
                                                              boolean previewCredit) {
        PurchaseRequestDraftModels.DraftView draft = readDraft(context, draftId, previewCredit);
        List<String> missing = new ArrayList<>();
        if (draft.lines().isEmpty()) missing.add("products");
        if (draft.destination() == null) missing.add("destination");
        if (draft.route() == null || draft.warehouseSelection() == null) missing.add("route");
        boolean commercialComplete = draft.paymentPreference() != null && draft.requestedDeliveryDate() != null
                && (!previewCredit || !"CREDIT_LINE".equals(draft.paymentPreference()) || "AVAILABLE".equals(draft.creditResult()));
        if (!commercialComplete) missing.add("commercial");
        return new PurchaseRequestDraftModels.ReviewView(draft, !draft.lines().isEmpty(), draft.destination() != null,
                draft.route() != null && draft.warehouseSelection() != null, commercialComplete,
                missing.isEmpty() && draft.status().equals(PurchaseRequestDraftStatus.READY_TO_SUBMIT.name()), missing);
    }

    @Transactional
    public PurchaseRequestDraftModels.DraftView submit(CurrentAccessContext context, UUID draftId, long expectedVersion, String idempotencyKey) {
        buyerWrite(context);
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 160) throw new IllegalArgumentException("Idempotency-Key is required");
        String requestHash = requestHash(draftId, expectedVersion);
        IdempotencyClaim existingClaim = jdbc.query("select request_hash,draft_id from sales.purchase_request_draft_idempotency where tenant_id=? and workspace_id=? and buyer_membership_id=? and idempotency_key=?", (rs, n) -> new IdempotencyClaim(rs.getString(1), rs.getObject(2, UUID.class)), tenant(context), workspace(context), context.membershipId().value(), idempotencyKey).stream().findFirst().orElse(null);
        if (existingClaim != null) {
            if (!requestHash.equalsIgnoreCase(existingClaim.requestHash())) throw new IllegalStateException("Idempotency-Key payload conflict");
            return get(context, existingClaim.draftId());
        }
        DraftRow draft = mutable(context, draftId, expectedVersion);
        if ("WALLET".equals(draft.paymentPreference())) requireWalletTenderEnabled();
        // Submission checks credit atomically at reservation and returns its precise rejection reason.
        PurchaseRequestDraftModels.ReviewView review = reviewDraft(context, draftId, false);
        if (!review.readyToSubmit()) throw new PurchaseRequestDraftInvariantException("Purchase request draft is not ready to submit");
        DELIVERY_LEAD_POLICY.validate(draft.requestedDeliveryDate(), clock);
        int idempotencyClaimed = jdbc.update("insert into sales.purchase_request_draft_idempotency (tenant_id,workspace_id,buyer_membership_id,idempotency_key,request_hash,draft_id,created_at) values (?,?,?,?,?,?,current_timestamp) on conflict do nothing", tenant(context), workspace(context), context.membershipId().value(), idempotencyKey, requestHash, draftId);
        if (idempotencyClaimed == 0) {
            var claim = jdbc.query("select request_hash,draft_id from sales.purchase_request_draft_idempotency where tenant_id=? and workspace_id=? and buyer_membership_id=? and idempotency_key=?", (rs, n) -> new IdempotencyClaim(rs.getString(1), rs.getObject(2, UUID.class)), tenant(context), workspace(context), context.membershipId().value(), idempotencyKey).stream().findFirst().orElseThrow();
            if (!requestHash.equalsIgnoreCase(claim.requestHash())) throw new IllegalStateException("Idempotency-Key payload conflict");
            UUID claimedDraft = claim.draftId();
            if (!draftId.equals(claimedDraft)) return get(context, claimedDraft);
        }
        submitPurchaseRequest(context, draft);
        if (jdbc.update("update sales.purchase_request_draft set status='SUBMITTED',submitted_at=current_timestamp,"
                + "credit_result=case when payment_preference='CREDIT_LINE' then 'AVAILABLE' else credit_result end,"
                + "version=version+1,updated_at=current_timestamp where tenant_id=? and workspace_id=? and id=? and version=?",
                tenant(context), workspace(context), draftId, expectedVersion) != 1) {
            throw new PurchaseRequestDraftConcurrencyException();
        }
        return get(context, draftId);
    }

    private DraftRow mutable(CurrentAccessContext context, UUID id, long version) {
        DraftRow row = jdbc.query("select id,client_account_id,buyer_membership_id,status,version,requested_delivery_date,payment_preference,credit_result,route_provider,created_at,updated_at,submitted_at from sales.purchase_request_draft where tenant_id=? and workspace_id=? and id=? and buyer_membership_id=? for update", (rs, n) -> new DraftRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getLong(5), rs.getObject(6, LocalDate.class), rs.getString(7), rs.getString(8), rs.getString(9), rs.getTimestamp(10).toInstant(), rs.getTimestamp(11).toInstant(), rs.getTimestamp(12) == null ? null : rs.getTimestamp(12).toInstant()), tenant(context), workspace(context), id, context.membershipId().value()).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("Purchase request draft not found"));
        requireBuyerClient(context, row.clientAccountId);
        PurchaseRequestDraft.requireMutable(PurchaseRequestDraftStatus.valueOf(row.status));
        if (row.version != version) throw new PurchaseRequestDraftConcurrencyException();
        return row;
    }

    private void updateStatus(CurrentAccessContext context, UUID id, long version, boolean products, boolean destination, boolean route, boolean commercial) {
        PurchaseRequestDraftStatus status = PurchaseRequestDraft.status(products, destination, route, commercial);
        if (jdbc.update("update sales.purchase_request_draft set status=?,version=version+1,updated_at=current_timestamp where tenant_id=? and workspace_id=? and id=? and version=?", status.name(), tenant(context), workspace(context), id, version) != 1) {
            throw new PurchaseRequestDraftConcurrencyException();
        }
    }
    private boolean hasLines(UUID id, CurrentAccessContext c) { return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from sales.purchase_request_draft_line where tenant_id=? and workspace_id=? and draft_id=?)", Boolean.class, tenant(c), workspace(c), id)); }
    private boolean hasDestination(UUID id, CurrentAccessContext c) { return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from sales.purchase_request_draft_destination where tenant_id=? and workspace_id=? and draft_id=?)", Boolean.class, tenant(c), workspace(c), id)); }
    private boolean hasRoute(UUID id, CurrentAccessContext c) { return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from sales.purchase_request_draft_route where tenant_id=? and workspace_id=? and draft_id=?)", Boolean.class, tenant(c), workspace(c), id)); }
    private void clearRouteSnapshots(CurrentAccessContext c, UUID id) {
        jdbc.update("delete from sales.purchase_request_draft_route where tenant_id=? and workspace_id=? and draft_id=?", tenant(c), workspace(c), id);
        jdbc.update("delete from sales.purchase_request_draft_warehouse_selection where tenant_id=? and workspace_id=? and draft_id=?", tenant(c), workspace(c), id);
    }
    private boolean hasCommercial(DraftRow d) { return d.paymentPreference != null && d.requestedDeliveryDate != null; }
    private List<PurchaseRequestDraftModels.LineView> readLines(CurrentAccessContext context, UUID draftId) {
        return jdbc.query("select id,sku_id,sku_code_snapshot,presentation_snapshot,quantity,unit,base_unit_price,effective_unit_price,discount_amount,currency,notes from sales.purchase_request_draft_line where tenant_id=? and workspace_id=? and draft_id=? order by created_at,id",
                (rs, n) -> new PurchaseRequestDraftModels.LineView(rs.getObject("id", UUID.class).toString(), rs.getObject("sku_id", UUID.class).toString(), rs.getString("sku_code_snapshot"), rs.getString("presentation_snapshot"), rs.getBigDecimal("quantity"), rs.getString("unit"), rs.getBigDecimal("base_unit_price"), rs.getBigDecimal("effective_unit_price"), rs.getBigDecimal("discount_amount"), rs.getString("currency"), rs.getString("notes")), tenant(context), workspace(context), draftId);
    }

    private String currentCredit(CurrentAccessContext context, UUID clientId,
                                 List<PurchaseRequestDraftModels.LineView> lines) {
        if (lines.isEmpty()) return "UNAVAILABLE";
        String currency = lines.getFirst().currency();
        if (currency == null || lines.stream().anyMatch(line -> !currency.equals(line.currency()))) return "UNAVAILABLE";
        CustomerTermsSnapshot terms = customerTerms == null ? null : customerTerms.findTerms(
                tenant(context).toString(), workspace(context).toString(), clientId.toString()).orElse(null);
        if (terms == null || !terms.creditAllowed()) return "UNAVAILABLE";
        CreditExposureSnapshot exposure = creditExposure.find(tenant(context).toString(), workspace(context).toString(),
                clientId.toString(), currency);
        BigDecimal total = lines.stream().map(line -> line.quantity().multiply(line.effectiveUnitPrice()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return creditResult(true, terms, exposure, total);
    }

    static String creditResult(boolean creditPayment, CustomerTermsSnapshot terms,
                               CreditExposureSnapshot exposure, BigDecimal pricedTotal) {
        if (!creditPayment) return "NOT_APPLICABLE";
        if (terms == null || !terms.creditAllowed() || exposure == null || !exposure.active()
                || pricedTotal == null || pricedTotal.signum() <= 0) return "UNAVAILABLE";
        BigDecimal available = exposure.availableForNewCredit();
        return available.signum() > 0 && available.compareTo(pricedTotal) >= 0 ? "AVAILABLE" : "UNAVAILABLE";
    }
    private WarehouseRow selectWarehouse(CurrentAccessContext context, UUID draftId) {
        Map<UUID, BigDecimal> requested = jdbc.query("select sku_id,quantity from sales.purchase_request_draft_line where tenant_id=? and workspace_id=? and draft_id=? order by sku_id", (rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getBigDecimal(2)), tenant(context), workspace(context), draftId).stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        if (requested.isEmpty()) throw new PurchaseRequestDraftInvariantException(
                "Products must be complete before warehouse selection");
        var selected = warehouses.findFulfillable(tenant(context), workspace(context), requested);
        if (selected.isPresent()) return warehouseRow(selected.get());
        Map<UUID, BigDecimal> totalAvailability = warehouses.availability(tenant(context), workspace(context),
                requested.keySet().stream().toList());
        throw warehouseSelectionFailure(requested, totalAvailability);
    }

    static RuntimeException warehouseSelectionFailure(Map<UUID, BigDecimal> requested,
            Map<UUID, BigDecimal> totalAvailability) {
        boolean aggregateShortage = requested.entrySet().stream().anyMatch(entry ->
                totalAvailability.getOrDefault(entry.getKey(), BigDecimal.ZERO).compareTo(entry.getValue()) < 0);
        return aggregateShortage
                ? new WarehouseOperationException("INSUFFICIENT_SELLABLE_AVAILABILITY", false)
                : new PurchaseRequestDraftWarehouseSelectionUnavailableException();
    }

    private WarehouseSnapshot warehouseSnapshot(WarehouseRow row, Instant selectedAt) {
        return new WarehouseSnapshot(row.id.toString(), row.code, row.name, row.address,
                "PREFERRED_OPERATIONAL_FULFILLABLE", row.serviceStatus, row.priority, row.preferred,
                selectedAt, row.latitude, row.longitude);
    }

    private Map<String, Object> routeSnapshot(RouteSnapshot route, UUID warehouseId) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("schemaVersion", SCHEMA); value.put("provider", route.provider());
        value.put("estimated", !"GOOGLE".equals(route.provider())); value.put("reference", route.reference());
        value.put("originLabel", route.originLabel()); value.put("destinationLabel", route.destinationLabel());
        value.put("distanceMeters", route.distanceMeters());
        value.put("distanceKm", BigDecimal.valueOf(route.distanceMeters()).divide(BigDecimal.valueOf(1000), 3, java.math.RoundingMode.HALF_UP));
        value.put("durationSeconds", route.durationSeconds()); value.put("previewUrl", route.previewUrl());
        value.put("originWarehouseId", warehouseId); value.put("originLatitude", route.originLatitude());
        value.put("originLongitude", route.originLongitude()); value.put("destinationLatitude", route.destinationLatitude());
        value.put("destinationLongitude", route.destinationLongitude()); value.put("calculatedAt", route.calculatedAt());
        value.put("mode", route.mode()); value.put("path", route.path());
        return value;
    }

    private Map<String, Object> warehouseSelection(WarehouseRow warehouse, Instant selectedAt, RouteSnapshot route) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("schemaVersion", SCHEMA); value.put("strategy", "preferred-open-full-order-route-duration-distance-priority-id");
        value.put("warehouseId", warehouse.id); value.put("code", warehouse.code); value.put("name", warehouse.name);
        value.put("address", warehouse.address); value.put("serviceStatus", warehouse.serviceStatus);
        value.put("priority", warehouse.priority); value.put("preferred", warehouse.preferred);
        value.put("selectedAt", selectedAt); value.put("routeProvider", route.provider());
        value.put("estimated", !"GOOGLE".equals(route.provider()));
        return value;
    }

    private void submitPurchaseRequest(CurrentAccessContext context, DraftRow draft) {
        if ("WALLET".equals(draft.paymentPreference())) requireWalletTenderEnabled();
        UUID requestId = draft.id();
        String code = "PR-" + requestId.toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        String addressSnapshot = jdbc.query("select address_snapshot::text from sales.purchase_request_draft_destination where tenant_id=? and workspace_id=? and draft_id=?", (rs, n) -> rs.getString(1), tenant(context), workspace(context), draft.id()).stream().findFirst().orElse("{}");
        String routeSnapshot = jdbc.query("select route_snapshot::text from sales.purchase_request_draft_route where tenant_id=? and workspace_id=? and draft_id=?", (rs, n) -> rs.getString(1), tenant(context), workspace(context), draft.id()).stream().findFirst().orElse("{}");
        String warehouseSnapshot = jdbc.query("select selection_snapshot::text from sales.purchase_request_draft_warehouse_selection where tenant_id=? and workspace_id=? and draft_id=?", (rs, n) -> rs.getString(1), tenant(context), workspace(context), draft.id()).stream().findFirst().orElse("{}");
        Instant now = Instant.now();
        jdbc.update("insert into sales.purchase_request (id,tenant_id,workspace_id,client_account_id,buyer_membership_id,code,status,priority,requested_delivery_date,delivery_profile_snapshot,payment_option,comments,created_at,updated_at,submitted_at,version,delivery_address_snapshot,route_snapshot,warehouse_selection_snapshot,buyer_wallet_beneficiary_identity_id) values (?,?,?,?,?,?,'SUBMITTED','NORMAL',?,?,?,null,?,?,?,0,?::jsonb,?::jsonb,?::jsonb,?) on conflict (id) do nothing", requestId, tenant(context), workspace(context), draft.clientAccountId(), draft.buyerMembershipId(), code, draft.requestedDeliveryDate(), addressSnapshot, draft.paymentPreference(), Timestamp.from(draft.createdAt()), Timestamp.from(now), Timestamp.from(now), addressSnapshot, routeSnapshot, warehouseSnapshot, "WALLET".equals(draft.paymentPreference()) ? context.userId().value() : null);
        List<DraftLine> draftLines = jdbc.query("select sku_id,quantity,unit,effective_unit_price,currency,notes from sales.purchase_request_draft_line where tenant_id=? and workspace_id=? and draft_id=? order by created_at,id",
                (rs, n) -> new DraftLine(rs.getObject(1, UUID.class), rs.getBigDecimal(2), rs.getString(3), rs.getBigDecimal(4), rs.getString(5), rs.getString(6)), tenant(context), workspace(context), draft.id());
        List<SubmittedLine> lines = draftLines.stream().map(line -> {
            var sku = sellableSkus.findActive(tenant(context), workspace(context), draft.clientAccountId(),
                            line.skuId(), line.quantity())
                    .orElseThrow(() -> new IllegalStateException("SKU must remain active before submission"));
            if (sku.price().compareTo(line.amount()) != 0 || !sku.currency().equalsIgnoreCase(line.currency())) {
                throw new com.nexa.api.salescommitment.application.exception.CommercialBusinessException("COMMERCIAL_POLICY_CHANGED");
            }
            String catalogItemId = sku.legacyCatalogItemId() == null || sku.legacyCatalogItemId().isBlank()
                    ? sku.skuCode() : sku.legacyCatalogItemId();
            return new SubmittedLine(catalogItemId, sku.familyId(), sku.familyCode(), sku.skuCode(), sku.presentation(),
                    line.quantity(), line.unit(), line.amount(), line.currency(), line.notes(), line.skuId());
        }).toList();
        jdbc.batchUpdate("insert into sales.purchase_request_line (id,purchase_request_id,catalog_item_id,product_family_id,product_family_code_snapshot,sku_id,sku_code_snapshot,item_name_snapshot,presentation_snapshot,quantity,unit,unit_price_amount,unit_price_currency,notes,created_at,updated_at,version) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, ?,0) on conflict (purchase_request_id,catalog_item_id) where superseded_at is null do nothing", lines, lines.size(), (ps, line) -> {
            ps.setObject(1, UUID.randomUUID()); ps.setObject(2, requestId); ps.setString(3, line.catalogItemId()); ps.setObject(4, line.familyId()); ps.setString(5, line.familyCode()); ps.setObject(6, line.skuId()); ps.setString(7, line.skuCode()); ps.setString(8, line.presentation()); ps.setString(9, line.presentation()); ps.setBigDecimal(10, line.quantity()); ps.setString(11, line.unit()); ps.setBigDecimal(12, line.amount()); ps.setString(13, line.currency()); ps.setString(14, line.notes()); ps.setTimestamp(15, Timestamp.from(now)); ps.setTimestamp(16, Timestamp.from(now));
        });
        if (commitments != null) {
            commitments.activateForPurchaseRequest(tenant(context), workspace(context), requestId);
        }
        Map<String, Object> payload = new LinkedHashMap<>(); payload.put("purchaseRequestId", requestId); payload.put("draftId", draft.id()); payload.put("clientAccountId", draft.clientAccountId()); payload.put("status", "SUBMITTED");
        canonicalOutbox.append("PURCHASE_REQUEST_SUBMITTED", "PurchaseRequest", requestId, tenant(context), workspace(context), now,
                "purchase-request-" + requestId, null, SCHEMA, payload);
    }
    private void requireBuyerClient(CurrentAccessContext context, UUID clientId) {
        String tenantId = tenant(context).toString();
        String workspaceId = workspace(context).toString();
        String membershipId = context.membershipId().value().toString();
        if (customers.findBuyerReference(tenantId, workspaceId, membershipId)
                .filter(com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAccountReference::active)
                .filter(reference -> reference.id().equals(clientId.toString())).isEmpty()) {
            throw new AccessDeniedException("Active Buyer account relationship is required");
        }
    }
    private static void buyerRead(CurrentAccessContext context) { if (!context.hasRole(MembershipRole.BUYER)) throw new IllegalStateException("Buyer surface required"); context.requirePermission(PermissionKey.BUYER_SALES_READ); }
    private static void buyerWrite(CurrentAccessContext context) { if (!context.hasRole(MembershipRole.BUYER)) throw new IllegalStateException("Buyer surface required"); context.requirePermission(PermissionKey.BUYER_SALES_WRITE); }
    private void requireWalletTenderEnabled() {
        if (!walletTenderEnabled) throw new com.nexa.api.payments.application.publicapi.BuyerWalletStoreUnavailableException();
    }
    private static UUID tenant(CurrentAccessContext c) { return c.tenantId().value(); }
    private static UUID workspace(CurrentAccessContext c) { return c.workspaceId().value(); }
    private String json(Map<String, Object> value) { try { return objectMapper.writeValueAsString(value); } catch (Exception e) { throw new IllegalStateException("Snapshot serialization failed", e); } }
    private static String nullSafe(String value) { return value == null ? "" : value; }
    private static String requestHash(UUID draftId, long expectedVersion) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((draftId + "|" + expectedVersion).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required", exception);
        }
    }

    private record DraftRow(UUID id, UUID clientAccountId, UUID buyerMembershipId, String status, long version, LocalDate requestedDeliveryDate, String paymentPreference, String creditResult, String routeProvider, Instant createdAt, Instant updatedAt, Instant submittedAt) { }
    private record IdempotencyClaim(String requestHash, UUID draftId) { }
    private record PriceRow(UUID skuId, UUID familyId, String familyCode, String skuCode, String presentation,
                            BigDecimal baseAmount, BigDecimal effectiveAmount, BigDecimal discountAmount,
                            String currency, Instant pricingAsOf) { }
    private record WarehouseRow(UUID id, String code, String name, String address, String serviceStatus,
                                int priority, boolean preferred, BigDecimal latitude, BigDecimal longitude) { }
    private record DraftLine(UUID skuId, BigDecimal quantity, String unit, BigDecimal amount, String currency, String notes) { }
    private record SubmittedLine(String catalogItemId, UUID familyId, String familyCode, String skuCode, String presentation, BigDecimal quantity, String unit, BigDecimal amount, String currency, String notes, UUID skuId) { }
    private static WarehouseRow warehouseRow(WarehouseSelectionQuery.WarehouseReference value) {
        return new WarehouseRow(value.id(), value.code(), value.name(), value.address(), value.serviceStatus(),
                value.priority(), value.preferred(), value.latitude(), value.longitude());
    }
}
