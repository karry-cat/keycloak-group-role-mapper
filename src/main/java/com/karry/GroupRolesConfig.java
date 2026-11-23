package com.karry;

import org.jboss.logging.Logger;
import org.keycloak.models.ProtocolMapperModel;
import org.keycloak.protocol.oidc.mappers.OIDCAttributeMapperHelper;

import java.util.Map;

/**
 * Immutable, parsed view of a {@link ProtocolMapperModel} configuration.
 *
 * <p>Deliberately separated from the mapper itself: parsing and validation are pure
 * functions over a string map, so they can be unit tested without a running Keycloak.</p>
 *
 * <p>Every behaviour that used to be implicit in the code (which client defines the
 * roles, how far up the group tree the tenant key lives, whether inherited role
 * mappings count) is expressed here as configuration with an explicit default.</p>
 */
record GroupRolesConfig(
        String claimName,
        String roleClientId,
        int tenantDepth,
        String tenantAttribute,
        boolean includeInheritedRoles,
        boolean omitWhenEmpty) {

    private static final Logger LOG = Logger.getLogger(GroupRolesConfig.class);

    /**
     * Client whose role namespace is read from the user's groups.
     * Empty means "the client the token is issued to" ({@code azp}).
     */
    static final String ROLE_CLIENT_ID = "role.client.id";

    /** Number of parent hops between the user's group and the group that carries the tenant key. */
    static final String TENANT_DEPTH = "tenant.depth";

    /** Optional group attribute used as the tenant key instead of the group name. */
    static final String TENANT_ATTRIBUTE = "tenant.attribute";

    /** Whether client roles assigned to ancestor groups of the user's group are included. */
    static final String INCLUDE_INHERITED_ROLES = "roles.inherited";

    /** Whether the claim is omitted entirely when the user holds no group roles. */
    static final String OMIT_WHEN_EMPTY = "claim.omit.when.empty";

    static final String DEFAULT_CLAIM_NAME = "group_roles";
    static final int DEFAULT_TENANT_DEPTH = 1;

    static GroupRolesConfig from(ProtocolMapperModel mappingModel) {
        Map<String, String> raw = mappingModel.getConfig() == null ? Map.of() : mappingModel.getConfig();

        return new GroupRolesConfig(
                defaultIfBlank(raw.get(OIDCAttributeMapperHelper.TOKEN_CLAIM_NAME), DEFAULT_CLAIM_NAME),
                trimToNull(raw.get(ROLE_CLIENT_ID)),
                parseDepth(raw.get(TENANT_DEPTH)),
                trimToNull(raw.get(TENANT_ATTRIBUTE)),
                parseBoolean(raw.get(INCLUDE_INHERITED_ROLES), false),
                parseBoolean(raw.get(OMIT_WHEN_EMPTY), true));
    }

    /** True when no role-source client is configured and the token's own client must be used. */
    boolean usesTokenClient() {
        return roleClientId == null;
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean parseBoolean(String value, boolean fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return Boolean.parseBoolean(value.trim());
    }

    private static int parseDepth(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_TENANT_DEPTH;
        }
        try {
            int depth = Integer.parseInt(value.trim());
            if (depth < 0) {
                LOG.warnf("Group Roles mapper: '%s' must not be negative (got %d); using %d.",
                        TENANT_DEPTH, depth, DEFAULT_TENANT_DEPTH);
                return DEFAULT_TENANT_DEPTH;
            }
            return depth;
        } catch (NumberFormatException e) {
            LOG.warnf("Group Roles mapper: '%s' is not a number (got '%s'); using %d.",
                    TENANT_DEPTH, value, DEFAULT_TENANT_DEPTH);
            return DEFAULT_TENANT_DEPTH;
        }
    }
}
