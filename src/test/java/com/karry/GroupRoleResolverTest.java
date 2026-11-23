package com.karry;

import org.junit.jupiter.api.Test;
import org.keycloak.models.ClientModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GroupRoleResolverTest {

    private final ClientModel adminClient = mock(ClientModel.class);
    private final ClientModel otherClient = mock(ClientModel.class);

    private static GroupRolesConfig config(int depth, String attribute, boolean inherited) {
        return new GroupRolesConfig("group_roles", null, depth, attribute, inherited, true);
    }

    @Test
    void tenantIsTheParentGroupNameByDefault() {
        GroupModel tenant = group("acme-corp", null);
        GroupModel leaf = group("acme-corp-admins", tenant);
        mapRoles(leaf, adminClient, "admin");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, false)).resolve(userIn(leaf), adminClient);

        assertEquals(Map.of("acme-corp", List.of("admin")), result);
    }

    @Test
    void depthZeroUsesTheGroupItselfAsTenant() {
        GroupModel tenant = group("acme-corp", null);
        GroupModel leaf = group("acme-corp-admins", tenant);
        mapRoles(leaf, adminClient, "admin");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(0, null, false)).resolve(userIn(leaf), adminClient);

        assertEquals(Map.of("acme-corp-admins", List.of("admin")), result);
    }

    @Test
    void skipsMembershipsTooShallowForTheConfiguredDepth() {
        GroupModel tenant = group("acme-corp", null);
        mapRoles(tenant, adminClient, "admin");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, false)).resolve(userIn(tenant), adminClient);

        assertTrue(result.isEmpty());
    }

    @Test
    void tenantAttributeWinsOverGroupName() {
        GroupModel tenant = group("Acme Corp", null);
        when(tenant.getFirstAttribute("slug")).thenReturn("acme-corp");
        GroupModel leaf = group("acme-corp-admins", tenant);
        mapRoles(leaf, adminClient, "admin");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, "slug", false)).resolve(userIn(leaf), adminClient);

        assertEquals(Map.of("acme-corp", List.of("admin")), result);
    }

    @Test
    void tenantAttributeFallsBackToGroupNameWhenMissing() {
        GroupModel tenant = group("globex", null);
        GroupModel leaf = group("globex-viewers", tenant);
        mapRoles(leaf, adminClient, "viewer");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, "slug", false)).resolve(userIn(leaf), adminClient);

        assertEquals(Map.of("globex", List.of("viewer")), result);
    }

    @Test
    void readsRolesFromTheGivenClientOnly() {
        GroupModel tenant = group("acme-corp", null);
        GroupModel leaf = group("acme-corp-admins", tenant);
        mapRoles(leaf, adminClient, "admin");
        mapRoles(leaf, otherClient, "some-other-role");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, false)).resolve(userIn(leaf), adminClient);

        assertEquals(Map.of("acme-corp", List.of("admin")), result);
    }

    @Test
    void inheritedRolesAreOptOutByDefault() {
        GroupModel tenant = group("acme-corp", null);
        GroupModel leaf = group("acme-corp-admins", tenant);
        mapRoles(tenant, adminClient, "operator");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, false)).resolve(userIn(leaf), adminClient);

        assertTrue(result.isEmpty());
    }

    @Test
    void inheritedRolesIncludeAncestorMappingsWhenEnabled() {
        GroupModel tenant = group("acme-corp", null);
        GroupModel leaf = group("acme-corp-admins", tenant);
        mapRoles(tenant, adminClient, "operator");
        mapRoles(leaf, adminClient, "admin");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, true)).resolve(userIn(leaf), adminClient);

        assertEquals(Map.of("acme-corp", List.of("admin", "operator")), result);
    }

    @Test
    void mergesSubGroupsOfTheSameTenantAndDeduplicates() {
        GroupModel tenant = group("acme-corp", null);
        GroupModel admins = group("acme-corp-admins", tenant);
        GroupModel operators = group("acme-corp-operators", tenant);
        mapRoles(admins, adminClient, "admin", "viewer");
        mapRoles(operators, adminClient, "operator", "viewer");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, false)).resolve(userIn(admins, operators), adminClient);

        assertEquals(Map.of("acme-corp", List.of("admin", "operator", "viewer")), result);
    }

    @Test
    void separatesTenantsAndSortsThem() {
        GroupModel acme = group("acme-corp", null);
        GroupModel globex = group("globex", null);
        GroupModel acmeAdmins = group("acme-corp-admins", acme);
        GroupModel globexViewers = group("globex-viewers", globex);
        mapRoles(acmeAdmins, adminClient, "admin");
        mapRoles(globexViewers, adminClient, "viewer");

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, false)).resolve(userIn(globexViewers, acmeAdmins), adminClient);

        assertEquals(List.of("acme-corp", "globex"), List.copyOf(result.keySet()));
        assertEquals(List.of("admin"), result.get("acme-corp"));
        assertEquals(List.of("viewer"), result.get("globex"));
    }

    @Test
    void groupsWithoutRolesAreAbsent() {
        GroupModel tenant = group("acme-corp", null);
        GroupModel leaf = group("acme-corp-members", tenant);

        SortedMap<String, List<String>> result =
                new GroupRoleResolver(config(1, null, false)).resolve(userIn(leaf), adminClient);

        assertTrue(result.isEmpty());
    }

    // ------------------------------------------------------------------ helpers

    private static GroupModel group(String name, GroupModel parent) {
        GroupModel group = mock(GroupModel.class);
        when(group.getName()).thenReturn(name);
        when(group.getParent()).thenReturn(parent);
        when(group.getClientRoleMappingsStream(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> Stream.empty());
        return group;
    }

    private static void mapRoles(GroupModel group, ClientModel client, String... roleNames) {
        when(group.getClientRoleMappingsStream(client))
                .thenAnswer(invocation -> Arrays.stream(roleNames).map(GroupRoleResolverTest::role));
    }

    private static RoleModel role(String name) {
        RoleModel role = mock(RoleModel.class);
        when(role.getName()).thenReturn(name);
        return role;
    }

    private static UserModel userIn(GroupModel... groups) {
        UserModel user = mock(UserModel.class);
        when(user.getGroupsStream()).thenAnswer(invocation -> Arrays.stream(groups));
        return user;
    }
}
