package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.TenantConfigurationModels;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.TenantConfigurationPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.OperationalSettingsAccess;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.TenantExternalConfigurationSource;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.BuyerCatalogSetting;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.CustomFieldDefinition;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.OperationalSettings;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.OrganizationLegalAddress;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.OrganizationProfile;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.ReferencePlanAssignment;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.RegionalSettings;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.TenantSecuritySettings;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration.UnitPreferences;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Repository
@ConditionalOnProperty(prefix = "nexa.jdbc", name = "adapters-enabled", havingValue = "true", matchIfMissing = true)
public class JdbcTenantConfigurationAdapter implements TenantConfigurationPort {
	private final JdbcTemplate jdbc;
	private final TenantExternalConfigurationSource externalConfiguration;

	public JdbcTenantConfigurationAdapter(JdbcTemplate jdbc,
			TenantExternalConfigurationSource externalConfiguration) {
		this.jdbc = jdbc;
		this.externalConfiguration = externalConfiguration;
	}

	@Override
	public TenantConfigurationModels.RoleToolsView roleTools(UUID tenant, UUID workspace) {
		return jdbc.query("""
				select upper(r.code) as role_code, p.permission_key, d.role_code is null as enabled,
				       coalesce(v.version, 0) as version
				from tenant_management.role_definition r
				join tenant_management.role_permission p on p.role_id=r.id
				left join tenant_management.workspace_tool_revision v on v.tenant_id=? and v.workspace_id=?
				left join tenant_management.disabled_role_tool d on d.tenant_id=v.tenant_id and d.workspace_id=v.workspace_id
				    and d.role_code=r.code and d.permission_key=p.permission_key
				where r.tenant_id is null and r.status='ACTIVE'
				  and tenant_management.is_configurable_role_tool(r.code, p.permission_key)
				order by r.code, p.permission_key
				""", rs -> {
			var tools = new ArrayList<TenantConfigurationModels.RoleTool>();
			long version = 0;
			while (rs.next()) {
				version = rs.getLong("version");
				tools.add(new TenantConfigurationModels.RoleTool(rs.getString("role_code"),
						rs.getString("permission_key"), rs.getBoolean("enabled")));
			}
			return new TenantConfigurationModels.RoleToolsView(version, tools);
		}, tenant, workspace);
	}

	@Override
	public boolean changeRoleTool(UUID tenant, UUID workspace, TenantConfigurationModels.RoleTool change, long version) {
		int changed = version == 0 ? jdbc.update("""
				insert into tenant_management.workspace_tool_revision (tenant_id,workspace_id,version)
				values (?,?,1) on conflict do nothing
				""", tenant, workspace) : jdbc.update("""
				update tenant_management.workspace_tool_revision set version=version+1
				where tenant_id=? and workspace_id=? and version=?
				""", tenant, workspace, version);
		if (changed != 1) return false;
		String sql = change.enabled() ? """
				delete from tenant_management.disabled_role_tool
				where tenant_id=? and workspace_id=? and role_code=? and permission_key=?
				""" : """
				insert into tenant_management.disabled_role_tool (tenant_id, workspace_id, role_code, permission_key)
				values (?,?,?,?)
				""";
		return jdbc.update(sql, tenant, workspace, change.role().toLowerCase(Locale.ROOT), change.permission()) == 1;
	}

	@Override
	public BuyerCatalogSetting findBuyerCatalogSetting(String tenantId) {
		return jdbc.query("""
				select enabled, version from tenant_management.buyer_catalog_setting where tenant_id = ?
				""", (rs, row) -> new BuyerCatalogSetting(rs.getBoolean("enabled"), rs.getLong("version")),
				uuid(tenantId)).stream().findFirst().orElse(BuyerCatalogSetting.DEFAULT);
	}

	@Override
	public int updateBuyerCatalogSetting(String tenantId, boolean enabled, long expectedVersion) {
		if (expectedVersion == 0) {
			return jdbc.update("""
					insert into tenant_management.buyer_catalog_setting (tenant_id, enabled, version)
					values (?, ?, 1) on conflict (tenant_id) do nothing
					""", uuid(tenantId), enabled);
		}
		return jdbc.update("""
				update tenant_management.buyer_catalog_setting set enabled = ?, version = version + 1
				where tenant_id = ? and version = ?
				""", enabled, uuid(tenantId), expectedVersion);
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Optional<OrganizationProfile> findOrganizationProfile(String tenantId) {
		ensureTenantDefaults(tenantId);
		bindOrganizationScope(tenantId);
		return jdbc.query("select legal_name,display_name,business_identifier,operation_category,version,ruc,logo_png_base64,"
				+ "legal_address_country_code,legal_address_line,legal_address_department_code,legal_address_province_code,"
				+ "legal_address_district_code,legal_address_road_type,legal_address_street_name,legal_address_street_number,"
				+ "legal_address_interior,legal_address_postal_code,legal_address_reference "
				+ "from tenant_management.organization_settings settings left join tenant_management.organization_brand brand "
				+ "on brand.tenant_id=settings.tenant_id where settings.tenant_id=?",
				(rs, row) -> new OrganizationProfile(rs.getString("legal_name"), rs.getString("display_name"),
						rs.getString("business_identifier"), rs.getString("operation_category"), rs.getLong("version"),
						rs.getString("ruc"), legalAddress(rs), rs.getString("logo_png_base64")), uuid(tenantId)).stream().findFirst();
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
	public Optional<TenantConfigurationModels.OrganizationBrandView> findOrganizationBrand(String tenantId) {
		bindOrganizationScope(tenantId);
		return jdbc.query("""
				select coalesce(settings.display_name, tenant.name), brand.logo_png_base64
				  from tenant_management.tenant tenant
				  left join tenant_management.organization_settings settings on settings.tenant_id=tenant.id
				  left join tenant_management.organization_brand brand on brand.tenant_id=tenant.id
				 where tenant.id=?
				""", (rs, row) -> new TenantConfigurationModels.OrganizationBrandView(rs.getString(1), rs.getString(2)),
				uuid(tenantId)).stream().findFirst();
	}

	@Override
	@Transactional
	public int updateOrganizationProfile(String tenantId, OrganizationProfile profile) {
		OrganizationLegalAddress address = profile.legalAddress();
		int updated = jdbc.update("update tenant_management.organization_settings set legal_name=?,display_name=?,business_identifier=?,operation_category=?,ruc=?,"
				+ "legal_address_country_code=?,legal_address_line=?,legal_address_department_code=?,legal_address_province_code=?,"
				+ "legal_address_district_code=?,legal_address_road_type=?,legal_address_street_name=?,legal_address_street_number=?,"
				+ "legal_address_interior=?,legal_address_postal_code=?,legal_address_reference=?,updated_at=current_timestamp,version=version+1 "
				+ "where tenant_id=? and version=?",
				profile.legalName(), profile.displayName(), profile.businessIdentifier(), profile.operationCategory(), profile.ruc(),
				address == null ? null : address.countryCode(), address == null ? null : address.addressLine(),
				address == null ? null : address.departmentCode(), address == null ? null : address.provinceCode(),
				address == null ? null : address.districtCode(), address == null ? null : address.roadType(),
				address == null ? null : address.streetName(), address == null ? null : address.streetNumber(),
				address == null ? null : address.interior(), address == null ? null : address.postalCode(),
				address == null ? null : address.reference(), uuid(tenantId), profile.version());
		if (updated == 0) return 0;
		bindOrganizationScope(tenantId);
		if (profile.logoPngBase64() == null) {
			jdbc.update("delete from tenant_management.organization_brand where tenant_id=?", uuid(tenantId));
		} else {
			jdbc.update("insert into tenant_management.organization_brand (tenant_id,logo_png_base64) values (?,?) "
					+ "on conflict (tenant_id) do update set logo_png_base64=excluded.logo_png_base64",
					uuid(tenantId), profile.logoPngBase64());
		}
		return updated;
	}

	private void bindOrganizationScope(String tenantId) {
		jdbc.queryForObject("select set_config('app.current_tenant_id', ?, true)", String.class, tenantId);
	}

	private static OrganizationLegalAddress legalAddress(ResultSet rs) throws SQLException {
		String countryCode = rs.getString("legal_address_country_code");
		if (countryCode == null) return null;
		return new OrganizationLegalAddress(countryCode, rs.getString("legal_address_line"),
				rs.getString("legal_address_department_code"), rs.getString("legal_address_province_code"),
				rs.getString("legal_address_district_code"), rs.getString("legal_address_road_type"),
				rs.getString("legal_address_street_name"), rs.getString("legal_address_street_number"),
				rs.getString("legal_address_interior"), rs.getString("legal_address_postal_code"),
				rs.getString("legal_address_reference"));
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Optional<RegionalSettings> findRegionalSettings(String tenantId) {
		ensureTenantDefaults(tenantId);
		return jdbc.query("select timezone,language,currency,country_region,date_time_policy,locale,version from tenant_management.regional_settings where tenant_id=?",
				(rs, row) -> new RegionalSettings(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getLong(7)), uuid(tenantId)).stream().findFirst();
	}

	@Override
	public int updateRegionalSettings(String tenantId, RegionalSettings settings) {
		return jdbc.update("update tenant_management.regional_settings set timezone=?,language=?,currency=?,country_region=?,date_time_policy=?,locale=?,updated_at=current_timestamp,version=version+1 where tenant_id=? and version=?",
				settings.timezone(), settings.language(), settings.currency(), settings.countryRegion(), settings.dateTimePolicy(), settings.locale(), uuid(tenantId), settings.version());
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Optional<UnitPreferences> findUnitPreferences(String tenantId) {
		ensureTenantDefaults(tenantId);
		return jdbc.query("select mass_unit,temperature_unit,distance_unit,volume_unit,version from tenant_management.unit_preferences where tenant_id=?",
				(rs, row) -> new UnitPreferences(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5)), uuid(tenantId)).stream().findFirst();
	}

	@Override
	public int updateUnitPreferences(String tenantId, UnitPreferences preferences) {
		return jdbc.update("update tenant_management.unit_preferences set mass_unit=?,temperature_unit=?,distance_unit=?,volume_unit=?,updated_at=current_timestamp,version=version+1 where tenant_id=? and version=?",
				preferences.massUnit(), preferences.temperatureUnit(), preferences.distanceUnit(), preferences.volumeUnit(), uuid(tenantId), preferences.version());
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Optional<OperationalSettings> findOperationalSettings(String workspaceId) {
		ensureWorkspaceDefaults(workspaceId);
		return jdbc.query("select warehouse_preference_strategy,order_cutoff_policy,fulfillment_defaults,inventory_visibility_policy,buyer_availability_policy,operating_hours_start,operating_hours_end,order_cutoff_minutes,thermal_log_required,version from tenant_management.operational_settings where workspace_id=?",
				(rs, row) -> new OperationalSettings(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getTime(6).toLocalTime(), rs.getTime(7).toLocalTime(), rs.getInt(8), rs.getBoolean(9), rs.getLong(10)), uuid(workspaceId)).stream().findFirst();
	}

	@Override
	@Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
	public Optional<OperationalSettingsAccess.PurchaseRequestExpiryPolicySource> findPurchaseRequestExpiryPolicy(
			String tenantId, String workspaceId) {
		return jdbc.query("select settings.workspace_id as settings_workspace_id, "
				+ "settings.purchase_request_expiry_days as expiry_days, settings.version as source_version "
				+ "from tenant_management.workspace ws "
				+ "left join tenant_management.operational_settings settings on settings.workspace_id=ws.id "
				+ "where ws.tenant_id=? and ws.id=?",
				(rs, row) -> {
					boolean present = rs.getObject("settings_workspace_id") != null;
					var state = present ? OperationalSettingsAccess.SourceState.PRESENT
							: OperationalSettingsAccess.SourceState.CONFIRMED_ABSENT;
					Long sourceVersion = present ? rs.getLong("source_version") : null;
					int expiryDays = present ? rs.getInt("expiry_days") : 3;
					return new OperationalSettingsAccess.PurchaseRequestExpiryPolicySource(
							new TenantId(java.util.UUID.fromString(tenantId)),
							new WorkspaceId(java.util.UUID.fromString(workspaceId)),
							state, sourceVersion, expiryDays);
				}, uuid(tenantId), uuid(workspaceId)).stream().findFirst();
	}

	@Override
	public int updateOperationalSettings(String workspaceId, OperationalSettings settings) {
		return jdbc.update("update tenant_management.operational_settings set warehouse_preference_strategy=?,order_cutoff_policy=?,fulfillment_defaults=?,inventory_visibility_policy=?,buyer_availability_policy=?,operating_hours_start=?,operating_hours_end=?,order_cutoff_minutes=?,thermal_log_required=?,updated_at=current_timestamp,version=version+1 where workspace_id=? and version=?",
				settings.defaultWarehouseSelectionPolicy(), settings.orderCutoffPolicy(), settings.fulfillmentDefaults(), settings.inventoryVisibilityPolicy(), settings.buyerAvailabilityPolicy(), Time.valueOf(settings.operatingHoursStart()), Time.valueOf(settings.operatingHoursEnd()), settings.orderCutoffMinutes(), settings.thermalLogRequired(), uuid(workspaceId), settings.version());
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Optional<TenantConfigurationModels.WorkspaceSettingsView> findWorkspaceSettings(String workspaceId) {
		ensureWorkspaceDefaults(workspaceId);
		return jdbc.query("select ws.workspace_id,ws.default_workspace_behavior,os.warehouse_preference_strategy,ws.version from tenant_management.workspace_settings ws join tenant_management.operational_settings os on os.workspace_id=ws.workspace_id where ws.workspace_id=?",
				(rs, row) -> new TenantConfigurationModels.WorkspaceSettingsView(rs.getObject(1).toString(), rs.getString(2), rs.getString(3), rs.getLong(4)), uuid(workspaceId)).stream().findFirst();
	}

	@Override
	public int updateWorkspaceSettings(String workspaceId, String defaultBehavior, String warehouseStrategy, long expectedVersion) {
		ensureWorkspaceDefaults(workspaceId);
		int updated = jdbc.update("update tenant_management.workspace_settings set default_workspace_behavior=?,updated_at=current_timestamp,version=version+1 where workspace_id=? and version=?",
				defaultBehavior, uuid(workspaceId), expectedVersion);
		if (updated == 1) {
			jdbc.update("update tenant_management.operational_settings set warehouse_preference_strategy=?,updated_at=current_timestamp,version=version+1 where workspace_id=?",
					warehouseStrategy, uuid(workspaceId));
		}
		return updated;
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public List<TenantConfigurationModels.NotificationPreferenceView> findNotificationPreferences(String workspaceId) {
		ensureWorkspaceDefaults(workspaceId);
		return externalConfiguration.notificationPreferences(uuid(workspaceId)).stream()
				.map(value -> new TenantConfigurationModels.NotificationPreferenceView(value.eventCategory(),
						value.channel(), value.enabled(), value.version()))
				.toList();
	}

	@Override
	public TenantConfigurationModels.NotificationPreferenceView validateNotificationPreference(
			TenantConfigurationModels.NotificationPreferenceView preference) {
		TenantExternalConfigurationSource.Preference validated = externalConfiguration.validateNotificationPreference(
				new TenantExternalConfigurationSource.Preference(preference.eventCategory(), preference.channel(),
						preference.enabled(), preference.version()));
		return new TenantConfigurationModels.NotificationPreferenceView(validated.eventCategory(), validated.channel(),
				validated.enabled(), validated.version());
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public long notificationVersion(String workspaceId) {
		ensureWorkspaceDefaults(workspaceId);
		return externalConfiguration.notificationVersion(uuid(workspaceId));
	}

	@Override
	public int updateNotificationPreference(String workspaceId,
			TenantConfigurationModels.NotificationPreferenceView preference) {
		return externalConfiguration.updateNotificationPreference(uuid(workspaceId),
				new TenantExternalConfigurationSource.Preference(preference.eventCategory(), preference.channel(),
						preference.enabled(), preference.version()));
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Optional<TenantSecuritySettings> findTenantSecuritySettings(String tenantId) {
		ensureTenantDefaults(tenantId);
		return jdbc.query("select password_min_length,session_duration_minutes,invitation_expiration_hours,required_email_domain,version from tenant_management.tenant_security_settings where tenant_id=?",
				(rs, row) -> new TenantSecuritySettings(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getLong(5)), uuid(tenantId)).stream().findFirst();
	}

	@Override
	public int updateTenantSecuritySettings(String tenantId, TenantSecuritySettings settings) {
		return jdbc.update("update tenant_management.tenant_security_settings set password_min_length=?,session_duration_minutes=?,invitation_expiration_hours=?,required_email_domain=?,updated_at=current_timestamp,version=version+1 where tenant_id=? and version=?",
				settings.passwordMinLength(), settings.sessionDurationMinutes(), settings.invitationExpirationHours(), settings.requiredEmailDomain(), uuid(tenantId), settings.version());
	}

	@Override
	public List<TenantConfigurationModels.CustomFieldView> findCustomFields(String tenantId, String workspaceId, String scope, boolean includeInactive) {
		StringBuilder sql = new StringBuilder("select id,field_key,label,field_kind,scope,required,unique_value,display_order,active,version from tenant_management.custom_field_definition where tenant_id=? and workspace_id=?");
		List<Object> args = new ArrayList<>(List.of(uuid(tenantId), uuid(workspaceId)));
		if (scope != null && !scope.isBlank()) { sql.append(" and scope=?"); args.add(scope.toUpperCase(Locale.ROOT)); }
		if (!includeInactive) sql.append(" and active=true");
		sql.append(" order by display_order,label");
		return jdbc.query(sql.toString(), (rs, row) -> customField(rs), args.toArray());
	}

	@Override
	public Optional<TenantConfigurationModels.CustomFieldView> findCustomField(String tenantId, String workspaceId, UUID id) {
		return jdbc.query("select id,field_key,label,field_kind,scope,required,unique_value,display_order,active,version from tenant_management.custom_field_definition where tenant_id=? and workspace_id=? and id=?",
				(rs, row) -> customField(rs), uuid(tenantId), uuid(workspaceId), id).stream().findFirst();
	}

	@Override
	public int createCustomField(String tenantId, String workspaceId, CustomFieldDefinition definition) {
		Timestamp now = Timestamp.from(java.time.Instant.now());
		return jdbc.update("insert into tenant_management.custom_field_definition (id,tenant_id,workspace_id,field_key,label,field_kind,scope,required,unique_value,display_order,active,version,created_at,updated_at) values (?,?,?,?,?,?,?,?,?,?,?,0,?,?)",
				definition.id(), uuid(tenantId), uuid(workspaceId), definition.fieldKey(), definition.label(), definition.fieldKind(), definition.scope(), definition.required(), definition.uniqueValue(), definition.displayOrder(), definition.active(), now, now);
	}

	@Override
	public int updateCustomField(String tenantId, String workspaceId, UUID id, CustomFieldDefinition definition, long expectedVersion) {
		return jdbc.update("update tenant_management.custom_field_definition set field_key=?,label=?,field_kind=?,scope=?,required=?,unique_value=?,display_order=?,active=?,updated_at=current_timestamp,version=version+1 where tenant_id=? and workspace_id=? and id=? and version=?",
				definition.fieldKey(), definition.label(), definition.fieldKind(), definition.scope(), definition.required(), definition.uniqueValue(), definition.displayOrder(), definition.active(), uuid(tenantId), uuid(workspaceId), id, expectedVersion);
	}

	@Override
	public int updateCustomFieldActive(String tenantId, String workspaceId, UUID id, boolean active, long expectedVersion) {
		return jdbc.update("update tenant_management.custom_field_definition set active=?,updated_at=current_timestamp,version=version+1 where tenant_id=? and workspace_id=? and id=? and version=?",
				active, uuid(tenantId), uuid(workspaceId), id, expectedVersion);
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Optional<ReferencePlanAssignment> findReferencePlan(String tenantId) {
		ensureTenantDefaults(tenantId);
		return jdbc.query("select plan_code,monthly_price,seat_limit,workspace_limit,transaction_limit,version from tenant_management.reference_plan_assignment where tenant_id=?",
				(rs, row) -> new ReferencePlanAssignment(rs.getString(1), rs.getBigDecimal(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getLong(6)), uuid(tenantId)).stream().findFirst();
	}

	@Override
	public int updateReferencePlan(String tenantId, ReferencePlanAssignment plan, long expectedVersion) {
		return jdbc.update("update tenant_management.reference_plan_assignment set plan_code=?,monthly_price=?,seat_limit=?,workspace_limit=?,transaction_limit=?,updated_at=current_timestamp,version=version+1 where tenant_id=? and version=?",
				plan.planCode(), plan.monthlyPrice(), plan.seatLimit(), plan.workspaceLimit(), plan.transactionLimit(), uuid(tenantId), expectedVersion);
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public TenantConfigurationModels.PlanUsageView planUsage(String tenantId, String workspaceId) {
		ReferencePlanAssignment plan = findReferencePlan(tenantId).orElseThrow();
		Integer activeUsers = jdbc.queryForObject("select count(*) from tenant_management.workspace_membership where workspace_id=? and status='ACTIVE'", Integer.class, uuid(workspaceId));
		Integer workspaces = jdbc.queryForObject("select count(*) from tenant_management.workspace where tenant_id=? and status='ACTIVE'", Integer.class, uuid(tenantId));
		long transactions = externalConfiguration.salesTransactionCount(uuid(tenantId));
		return new TenantConfigurationModels.PlanUsageView(plan.planCode(), plan.monthlyPrice(), plan.seatLimit(), plan.workspaceLimit(), plan.transactionLimit(), activeUsers == null ? 0 : activeUsers, workspaces == null ? 0 : workspaces, transactions, plan.version());
	}

	private void ensureTenantDefaults(String tenantId) {
		UUID tenant = uuid(tenantId);
		jdbc.update("insert into tenant_management.organization_settings (tenant_id,legal_name,display_name,business_identifier,operation_category,version,updated_at) select id,name,name,null,'B2B_COLD_CHAIN_DISTRIBUTOR',0,current_timestamp from tenant_management.tenant where id=? on conflict (tenant_id) do nothing", tenant);
		jdbc.update("insert into tenant_management.regional_settings (tenant_id,version,updated_at) values (?,0,current_timestamp) on conflict (tenant_id) do nothing", tenant);
		jdbc.update("insert into tenant_management.unit_preferences (tenant_id,version,updated_at) values (?,0,current_timestamp) on conflict (tenant_id) do nothing", tenant);
		jdbc.update("insert into tenant_management.tenant_security_settings (tenant_id,version,updated_at) values (?,0,current_timestamp) on conflict (tenant_id) do nothing", tenant);
		jdbc.update("insert into tenant_management.reference_plan_assignment (tenant_id,version,updated_at) values (?,0,current_timestamp) on conflict (tenant_id) do nothing", tenant);
	}

	private void ensureWorkspaceDefaults(String workspaceId) {
		UUID workspace = uuid(workspaceId);
		jdbc.update("insert into tenant_management.workspace_settings (workspace_id,version,updated_at) values (?,0,current_timestamp) on conflict (workspace_id) do nothing", workspace);
		jdbc.update("insert into tenant_management.operational_settings (workspace_id,version,updated_at) values (?,0,current_timestamp) on conflict (workspace_id) do nothing", workspace);
		externalConfiguration.ensureNotificationDefaults(workspace);
	}

	private static TenantConfigurationModels.CustomFieldView customField(java.sql.ResultSet rs) throws java.sql.SQLException {
		return new TenantConfigurationModels.CustomFieldView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getBoolean(6), rs.getBoolean(7), rs.getInt(8), rs.getBoolean(9), rs.getLong(10));
	}
	private static UUID uuid(String value) { return UUID.fromString(value); }
}
