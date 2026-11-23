package com.karry;

import org.junit.jupiter.api.Test;
import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.ClientSessionContext;
import org.keycloak.models.GroupModel;
import org.keycloak.models.ProtocolMapperModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.representations.IDToken;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GroupRolesProtocolMapperTest {

    private final GroupRolesProtocolMapper mapper = new GroupRolesProtocolMapper();

    private final ClientModel roleClient = client("iot-campus-admin");
    private final ClientModel tokenClient = client("iot-campus-admin-service");
    private final RealmModel realm = mock(RealmModel.class);

    @Test
    void configuredRoleClientWinsOverTheClientThatRequestedTheToken() {
        // Regression test for service clients: the token is issued to iot-campus-admin-service,
        // but the roles are defined in iot-campus-admin.
        UserModel user = userWithRole("acme-corp", "acme-corp-admins", roleClient, "admin");
        when(realm.getClientByClientId("iot-campus-admin")).thenReturn(roleClient);

        IDToken token = new IDToken();
        mapper.setClaim(token, model(Map.of(GroupRolesConfig.ROLE_CLIENT_ID, "iot-campus-admin")),
                userSession(user), null, clientSessionContext(tokenClient));

        assertEquals(Map.of("acme-corp", List.of("admin")), token.getOtherClaims().get("group_roles"));
    }

    @Test
    void fallsBackToTheTokenClientWhenNoRoleClientIsConfigured() {
        UserModel user = userWithRole("acme-corp", "acme-corp-admins", tokenClient, "operator");

        IDToken token = new IDToken();
        mapper.setClaim(token, model(Map.of()), userSession(user), null,
                clientSessionContext(tokenClient));

        assertEquals(Map.of("acme-corp", List.of("operator")), token.getOtherClaims().get("group_roles"));
    }

    @Test
    void omitsTheClaimWhenTheUserHasNoGroupRoles() {
        UserModel user = userIn(group("acme-corp-admins", group("acme-corp", null)));
        when(realm.getClientByClientId("iot-campus-admin")).thenReturn(roleClient);

        IDToken token = new IDToken();
        mapper.setClaim(token, model(Map.of(GroupRolesConfig.ROLE_CLIENT_ID, "iot-campus-admin")),
                userSession(user), null, clientSessionContext(tokenClient));

        assertFalse(token.getOtherClaims().containsKey("group_roles"));
    }

    @Test
    void emitsAnEmptyObjectWhenOmitWhenEmptyIsDisabled() {
        UserModel user = userIn(group("acme-corp-admins", group("acme-corp", null)));
        when(realm.getClientByClientId("iot-campus-admin")).thenReturn(roleClient);

        IDToken token = new IDToken();
        mapper.setClaim(token, model(Map.of(
                        GroupRolesConfig.ROLE_CLIENT_ID, "iot-campus-admin",
                        GroupRolesConfig.OMIT_WHEN_EMPTY, "false")),
                userSession(user), null, clientSessionContext(tokenClient));

        assertEquals(Map.of(), token.getOtherClaims().get("group_roles"));
    }

    @Test
    void supportsNestedClaimNames() {
        UserModel user = userWithRole("acme-corp", "acme-corp-admins", roleClient, "admin");
        when(realm.getClientByClientId("iot-campus-admin")).thenReturn(roleClient);

        IDToken token = new IDToken();
        mapper.setClaim(token, model(Map.of(
                        GroupRolesConfig.ROLE_CLIENT_ID, "iot-campus-admin",
                        "claim.name", "app.group_roles")),
                userSession(user), null, clientSessionContext(tokenClient));

        Object app = token.getOtherClaims().get("app");
        assertNotNull(app);
        assertEquals(Map.of("acme-corp", List.of("admin")), ((Map<?, ?>) app).get("group_roles"));
    }

    @Test
    void emitsNothingWhenTheConfiguredRoleClientDoesNotExist() {
        UserModel user = userWithRole("acme-corp", "acme-corp-admins", roleClient, "admin");
        when(realm.getClientByClientId("does-not-exist")).thenReturn(null);

        IDToken token = new IDToken();
        mapper.setClaim(token, model(Map.of(GroupRolesConfig.ROLE_CLIENT_ID, "does-not-exist")),
                userSession(user), null, clientSessionContext(tokenClient));

        assertTrue(token.getOtherClaims().isEmpty());
    }

    @Test
    void emitsNothingWhenThereIsNoClientSessionAndNoConfiguredRoleClient() {
        UserModel user = userWithRole("acme-corp", "acme-corp-admins", tokenClient, "admin");

        IDToken token = new IDToken();
        ClientSessionContext noClientSession = mock(ClientSessionContext.class);
        when(noClientSession.getClientSession()).thenReturn(null);

        mapper.setClaim(token, model(Map.of()), userSession(user), null, noClientSession);

        assertNull(token.getOtherClaims().get("group_roles"));
    }

    // ------------------------------------------------------------------ helpers

    private static ProtocolMapperModel model(Map<String, String> config) {
        ProtocolMapperModel model = new ProtocolMapperModel();
        model.setName("group roles");
        model.setProtocolMapper(GroupRolesProtocolMapper.PROVIDER_ID);
        model.setConfig(new HashMap<>(config));
        return model;
    }

    private UserSessionModel userSession(UserModel user) {
        UserSessionModel userSession = mock(UserSessionModel.class);
        when(userSession.getUser()).thenReturn(user);
        when(userSession.getRealm()).thenReturn(realm);
        when(realm.getName()).thenReturn("test");
        return userSession;
    }

    private static ClientSessionContext clientSessionContext(ClientModel client) {
        AuthenticatedClientSessionModel clientSession = mock(AuthenticatedClientSessionModel.class);
        when(clientSession.getClient()).thenReturn(client);

        ClientSessionContext context = mock(ClientSessionContext.class);
        when(context.getClientSession()).thenReturn(clientSession);
        return context;
    }

    private static ClientModel client(String clientId) {
        ClientModel client = mock(ClientModel.class);
        when(client.getClientId()).thenReturn(clientId);
        return client;
    }

    /**
     * Builds {@code tenant/leaf} where {@code leaf} carries the given roles for {@code client}.
     */
    private static UserModel userWithRole(String tenantName, String leafName, ClientModel client,
                                          String... roles) {
        GroupModel tenant = group(tenantName, null);
        GroupModel leaf = group(leafName, tenant);
        when(leaf.getClientRoleMappingsStream(client)).thenAnswer(
                invocation -> Arrays.stream(roles).map(GroupRolesProtocolMapperTest::role));
        return userIn(leaf);
    }

    private static GroupModel group(String name, GroupModel parent) {
        GroupModel group = mock(GroupModel.class);
        when(group.getName()).thenReturn(name);
        when(group.getParent()).thenReturn(parent);
        when(group.getClientRoleMappingsStream(any())).thenAnswer(invocation -> Stream.empty());
        return group;
    }

    private static RoleModel role(String name) {
        RoleModel role = mock(RoleModel.class);
        when(role.getName()).thenReturn(name);
        return role;
    }

    private static UserModel userIn(GroupModel... groups) {
        UserModel user = mock(UserModel.class);
        when(user.getUsername()).thenReturn("alice");
        when(user.getGroupsStream()).thenAnswer(invocation -> Arrays.stream(groups));
        return user;
    }
}
