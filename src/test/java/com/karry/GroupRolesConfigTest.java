package com.karry;

import org.junit.jupiter.api.Test;
import org.keycloak.models.ProtocolMapperModel;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GroupRolesConfigTest {

    private static GroupRolesConfig parse(Map<String, String> config) {
        ProtocolMapperModel model = new ProtocolMapperModel();
        model.setConfig(new HashMap<>(config));
        return GroupRolesConfig.from(model);
    }

    @Test
    void appliesDefaultsWhenNothingIsConfigured() {
        GroupRolesConfig config = parse(Map.of());

        assertEquals("group_roles", config.claimName());
        assertNull(config.roleClientId());
        assertTrue(config.usesTokenClient());
        assertEquals(1, config.tenantDepth());
        assertNull(config.tenantAttribute());
        assertFalse(config.includeInheritedRoles());
        assertTrue(config.omitWhenEmpty());
    }

    @Test
    void parsesExplicitValues() {
        GroupRolesConfig config = parse(Map.of(
                "claim.name", "app.group_roles",
                GroupRolesConfig.ROLE_CLIENT_ID, " iot-campus-admin ",
                GroupRolesConfig.TENANT_DEPTH, "2",
                GroupRolesConfig.TENANT_ATTRIBUTE, "slug",
                GroupRolesConfig.INCLUDE_INHERITED_ROLES, "true",
                GroupRolesConfig.OMIT_WHEN_EMPTY, "false"));

        assertEquals("app.group_roles", config.claimName());
        assertEquals("iot-campus-admin", config.roleClientId());
        assertFalse(config.usesTokenClient());
        assertEquals(2, config.tenantDepth());
        assertEquals("slug", config.tenantAttribute());
        assertTrue(config.includeInheritedRoles());
        assertFalse(config.omitWhenEmpty());
    }

    @Test
    void blankClaimNameFallsBackToDefault() {
        assertEquals("group_roles", parse(Map.of("claim.name", "   ")).claimName());
    }

    @Test
    void depthZeroIsValid() {
        assertEquals(0, parse(Map.of(GroupRolesConfig.TENANT_DEPTH, "0")).tenantDepth());
    }

    @Test
    void invalidDepthFallsBackToDefault() {
        assertEquals(1, parse(Map.of(GroupRolesConfig.TENANT_DEPTH, "parent")).tenantDepth());
    }

    @Test
    void negativeDepthFallsBackToDefault() {
        assertEquals(1, parse(Map.of(GroupRolesConfig.TENANT_DEPTH, "-3")).tenantDepth());
    }

    @Test
    void blankRoleClientMeansTokenClient() {
        assertTrue(parse(Map.of(GroupRolesConfig.ROLE_CLIENT_ID, "  ")).usesTokenClient());
    }

    @Test
    void blankTenantAttributeIsTreatedAsAbsent() {
        assertNull(parse(Map.of(GroupRolesConfig.TENANT_ATTRIBUTE, " ")).tenantAttribute());
    }
}
