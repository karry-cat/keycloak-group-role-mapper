# Group-Scoped Roles — Implementation Guide

> **Goal:** A user can hold different roles in different groups (tenants). Authorization checks are always scoped to the group the request targets. The JWT carries the full group→roles mapping so checks remain **stateless**.

---

## 1. Data Model

### 1.1 Keycloak Concepts

| Keycloak Entity | Maps To | Example |
|---|---|---|
| **Group** | Business tenant / org / team | `/orgs/acme-corp`, `/orgs/globex` |
| **Group attribute** | Metadata on the group | `display_name = "Acme Corp"` |
| **Client role** | Permission within a client | `admin`, `operator`, `viewer` |
| **Group role mapping** | Assigns a client role to all members of a group | Group `acme-corp` → role `admin` for user Alice |

> **Why client roles, not realm roles?** Client roles are namespaced to your application client, so they won't collide with roles from other services in the same realm.

### 1.2 JWT Claim Structure (target)

```json
{
  "sub": "a]1b2c3d4-...",
  "group_roles": {
    "acme-corp": ["admin"],
    "globex": ["operator", "viewer"]
  }
}
```

- **Claim name:** `group_roles` (top-level, custom).
- **Shape:** `Map<String, List<String>>` — group slug → list of client role names.
- Only groups relevant to the requesting client are included.

---

## 2. Keycloak Setup

### 2.1 Create Client Roles

In your Keycloak admin console → **Clients** → your client (e.g. `blues-avatar-admin`) → **Roles** tab:

| Role | Description |
|---|---|
| `admin` | Full access within a group |
| `operator` | Read + limited write |
| `viewer` | Read-only |

### 2.2 Create Groups and Assign Roles Per Group

1. **Realm** → **Groups** → create top-level groups (e.g. `acme-corp`, `globex`).
2. For each group → **Members** tab → add users.
3. For each group → **Role mappings** tab → **Client roles** → select your client → assign the appropriate role.

> **Important:** Keycloak's group role mappings are _per user_. A user in Group A with `admin` and in Group B with `operator` is configured by:
> - Adding the user to Group A, then assigning client role `admin` to that user _within_ Group A's role mapping.
>
> However, Keycloak's built-in group role mapping assigns roles to **all** members of a group equally. For **per-user-per-group** roles, use one of:
>
> - **Sub-groups** (simplest): Create sub-groups like `acme-corp/admins`, `acme-corp/operators`. Assign the client role to the sub-group. Add the user to the appropriate sub-group.
> - **Group attributes**: Store role assignments as group attributes on the user (requires custom mapper logic, more complex).
>
> **Recommended: sub-group pattern.**

### 2.3 Sub-Group Structure (Recommended)

```
Groups
├── acme-corp
│   ├── acme-corp-admins      ← client role: admin
│   ├── acme-corp-operators   ← client role: operator
│   └── acme-corp-viewers     ← client role: viewer
└── globex
    ├── globex-admins          ← client role: admin
    └── globex-operators       ← client role: operator
```

- Add user Alice to `acme-corp-admins` → she gets `admin` in `acme-corp`.
- Add user Alice to `globex-operators` → she gets `operator` in `globex`.

### 2.4 Custom Protocol Mapper (Script Mapper — Dev Only)

> **⚠️ Keycloak 22+:** Script mappers are a **preview** feature disabled by default. Uploading scripts via the Admin Console is **no longer supported**. Scripts must be packaged in a JAR and deployed to `providers/`. Enable with `--features=scripts`.
>
> **For production, use the deployed Java mapper in §2.5 instead.**

This mapper reads the user's group memberships and their associated client roles, then emits the `group_roles` claim.

#### 2.4.1 Create the Script File

Create `group-roles-mapper.js`:

```javascript
// Keycloak Script Protocol Mapper (deployed via JAR)
// Emits: { "group_roles": { "acme-corp": ["admin"], "globex": ["operator"] } }

var Collectors = java.util.stream.Collectors;
var groups = user.getGroupsStream().collect(Collectors.toList());
var clientId = keycloakSession.getContext().getClient().getClientId();
var result = new java.util.HashMap();

for (var i = 0; i < groups.size(); i++) {
    var group = groups.get(i);
    var parent = group.getParent();

    // Only process sub-groups (leaf groups under an org parent)
    if (parent == null || parent.getParent() != null) continue;

    var orgSlug = parent.getName();

    // Get client role mappings for this group
    var clientModel = keycloakSession.getContext().getRealm()
        .getClientByClientId(clientId);
    var roleList = group.getClientRoleMappingsStream(clientModel)
        .map(function(r) { return r.getName(); })
        .collect(Collectors.toList());

    if (!roleList.isEmpty()) {
        // Merge if user is in multiple sub-groups of the same org
        if (result.containsKey(orgSlug)) {
            result.get(orgSlug).addAll(roleList);
        } else {
            result.put(orgSlug, new java.util.ArrayList(roleList));
        }
    }
}

exports = result;
```

> **Note:** Keycloak 26 uses **GraalJS** (not Nashorn). Stream `.iterator()` may not work as expected; use `.collect(Collectors.toList())` to materialise streams before iterating.

#### 2.4.2 Package as a JAR

Create a JAR with the following structure:

```
group-roles-script-mapper.jar
├── META-INF/
│   └── keycloak-scripts.json
└── group-roles-mapper.js
```

`META-INF/keycloak-scripts.json`:

```json
{
  "mappers": [
    {
      "name": "Group Roles Mapper",
      "fileName": "group-roles-mapper.js",
      "description": "Maps group sub-group roles to a group_roles JWT claim"
    }
  ]
}
```

#### 2.4.3 Deploy

```bash
cp group-roles-script-mapper.jar $KEYCLOAK_HOME/providers/
$KEYCLOAK_HOME/bin/kc.sh build
```

Start Keycloak with `--features=scripts`. The mapper appears in the Admin Console under **Mappers → Add mapper → Group Roles Mapper**.

Configure it on your client's dedicated scope:

| Field | Value |
|---|---|
| Token Claim Name | `group_roles` |
| Add to ID token | ✅ |
| Add to access token | ✅ |

### 2.5 Deployed Protocol Mapper (Production — Recommended)

For production, a compiled Java mapper is **required**. It is more secure, performant, and does not require the `scripts` preview feature.

#### 2.5.1 Maven Dependencies

```xml
<properties>
    <keycloak.version>26.4.0</keycloak.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.keycloak</groupId>
            <artifactId>keycloak-parent</artifactId>
            <version>${keycloak.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>org.keycloak</groupId>
        <artifactId>keycloak-core</artifactId>
        <scope>provided</scope>
    </dependency>
    <dependency>
        <groupId>org.keycloak</groupId>
        <artifactId>keycloak-server-spi</artifactId>
        <scope>provided</scope>
    </dependency>
    <dependency>
        <groupId>org.keycloak</groupId>
        <artifactId>keycloak-server-spi-private</artifactId>
        <scope>provided</scope>
    </dependency>
    <dependency>
        <groupId>org.keycloak</groupId>
        <artifactId>keycloak-services</artifactId>
        <scope>provided</scope>
    </dependency>
    <!-- Auto-generates META-INF/services at compile time -->
    <dependency>
        <groupId>com.google.auto.service</groupId>
        <artifactId>auto-service-annotations</artifactId>
        <version>1.1.1</version>
    </dependency>
    <dependency>
        <groupId>com.google.auto.service</groupId>
        <artifactId>auto-service</artifactId>
        <version>1.1.1</version>
        <scope>provided</scope>
    </dependency>
</dependencies>
```

#### 2.5.2 Mapper Implementation

```java
package com.example.keycloak.mapper;

import com.google.auto.service.AutoService;
import org.keycloak.models.*;
import org.keycloak.protocol.ProtocolMapper;
import org.keycloak.protocol.oidc.mappers.*;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.representations.IDToken;

import java.util.*;
import java.util.stream.Collectors;

@AutoService(ProtocolMapper.class)
public class GroupRolesProtocolMapper extends AbstractOIDCProtocolMapper
        implements OIDCAccessTokenMapper, OIDCIDTokenMapper, UserInfoTokenMapper {

    public static final String PROVIDER_ID = "group-roles-mapper";

    private static final List<ProviderConfigProperty> CONFIG_PROPERTIES = new ArrayList<>();

    static {
        OIDCAttributeMapperHelper.addIncludeInTokensConfig(CONFIG_PROPERTIES,
                GroupRolesProtocolMapper.class);
    }

    @Override
    public String getDisplayCategory() { return TOKEN_MAPPER_CATEGORY; }

    @Override
    public String getDisplayType() { return "Group Roles"; }

    @Override
    public String getHelpText() {
        return "Maps user's group sub-group memberships and their client roles "
             + "into a group_roles claim (Map<orgSlug, List<roleName>>).";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return CONFIG_PROPERTIES;
    }

    @Override
    public String getId() { return PROVIDER_ID; }

    @Override
    protected void setClaim(IDToken token, ProtocolMapperModel mappingModel,
                            UserSessionModel userSession, KeycloakSession session,
                            ClientSessionContext clientSessionCtx) {

        UserModel user = userSession.getUser();
        String clientId = clientSessionCtx.getClientSession()
                .getClient().getClientId();
        ClientModel client = session.getContext().getRealm()
                .getClientByClientId(clientId);

        Map<String, List<String>> groupRoles = new HashMap<>();

        user.getGroupsStream().forEach(group -> {
            GroupModel parent = group.getParent();
            // Only process sub-groups (leaf groups under a top-level org parent)
            if (parent == null || parent.getParent() != null) return;

            String orgSlug = parent.getName();
            List<String> roles = group.getClientRoleMappingsStream(client)
                    .map(RoleModel::getName)
                    .collect(Collectors.toList());

            if (!roles.isEmpty()) {
                groupRoles.merge(orgSlug, new ArrayList<>(roles),
                        (existing, incoming) -> {
                            existing.addAll(incoming);
                            return existing;
                        });
            }
        });

        token.getOtherClaims().put("group_roles", groupRoles);
    }
}
```

#### 2.5.3 SPI Service Registration (Automated via Google AutoService)

The `@AutoService(ProtocolMapper.class)` annotation on the mapper class (see §2.5.2) causes the annotation processor to **automatically generate** the file:

```
META-INF/services/org.keycloak.protocol.ProtocolMapper
```

in the compiled JAR at build time. No manual file creation is needed.

> **Why `org.keycloak.protocol.ProtocolMapper`?** In Keycloak's SPI architecture, `AbstractOIDCProtocolMapper` extends `AbstractProtocolMapper` which implements `ProtocolMapper` — the combined `Provider` + `ProviderFactory<ProtocolMapper>` interface. There is no `OIDCProtocolMapper` interface; all protocol mappers (OIDC, SAML, etc.) register under the same `ProtocolMapper` SPI.
>
> **Why AutoService?** It eliminates a common source of bugs — forgetting to update the services file when renaming/adding providers. The generated file is always in sync with the annotated class. It has zero runtime footprint (purely compile-time).
>
> **Alternative:** If you prefer not to use AutoService, create the file manually at `src/main/resources/META-INF/services/org.keycloak.protocol.ProtocolMapper` with content:
> ```
> com.example.keycloak.mapper.GroupRolesProtocolMapper
> ```

#### 2.5.4 Build & Deploy

```bash
mvn clean package
cp target/group-roles-mapper-1.0.0.jar $KEYCLOAK_HOME/providers/
$KEYCLOAK_HOME/bin/kc.sh build
```

> **Important:** After deploying a new provider JAR, you must run `kc.sh build` (or start with `--optimized=false`). Then restart Keycloak. No `--features` flag is needed for Java mappers.

The mapper appears in the Admin Console. Add it to your client's dedicated scope and configure which tokens to include it in.

---

## 3. Java Side — Spring Security Integration

### 3.1 Configuration Properties

```java
@ConfigurationProperties(prefix = "app.admin")
public class AdminProperties {
    // ... existing fields ...

    /** Keycloak client ID used to scope client roles in the JWT. */
    private String keycloakClientId = "blues-avatar-admin";

    /** JWT claim name containing the group→roles map. */
    private String groupRolesClaimName = "group_roles";
}
```

### 3.2 GroupRole Authority Model

```java
/**
 * A granted authority that carries both the group and the role.
 *
 * <p>Format: {@code ROLE_<GROUP>_<ROLE>} (e.g. {@code ROLE_ACME-CORP_ADMIN}).
 * This allows standard Spring Security {@code hasRole()} / {@code hasAuthority()}
 * checks while preserving group context.
 */
public final class GroupRoleAuthority implements GrantedAuthority {

    private final String group;
    private final String role;
    private final String authority;

    public GroupRoleAuthority(String group, String role) {
        this.group = group;
        this.role = role;
        this.authority = "ROLE_" + group.toUpperCase() + "_" + role.toUpperCase();
    }

    @Override
    public String getAuthority() { return authority; }

    public String getGroup() { return group; }
    public String getRole() { return role; }
}
```

### 3.3 Updated JWT Authentication Converter

```java
@Slf4j
@Component("adminJwtAuthenticationConverter")
@Profile("admin-ui")
@RequiredArgsConstructor
public class AdminJwtAuthenticationConverter
        implements Converter<Jwt, AbstractAuthenticationToken> {

    private final AdminProperties properties;

    @Override
    public AbstractAuthenticationToken convert(@NonNull Jwt jwt) {
        Collection<GrantedAuthority> authorities = extractGroupRoles(jwt);

        if (log.isDebugEnabled()) {
            log.debug("Admin JWT auth: user={}, subject={}, authorities={}",
                    jwt.getClaimAsString("preferred_username"),
                    jwt.getSubject(), authorities);
        }

        return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
    }

    @SuppressWarnings("unchecked")
    private Collection<GrantedAuthority> extractGroupRoles(Jwt jwt) {
        Map<String, Object> groupRoles = jwt.getClaimAsMap(
                properties.getGroupRolesClaimName());

        if (groupRoles == null || groupRoles.isEmpty()) {
            return Collections.emptyList();
        }

        List<GrantedAuthority> authorities = new ArrayList<>();

        for (Map.Entry<String, Object> entry : groupRoles.entrySet()) {
            String group = entry.getKey();
            if (!(entry.getValue() instanceof List<?> roles)) continue;

            for (Object role : roles) {
                if (role instanceof String r) {
                    authorities.add(new GroupRoleAuthority(group, r));
                }
            }
        }

        return Collections.unmodifiableList(authorities);
    }
}
```

### 3.4 SpEL Helper Bean

Register a helper for clean `@PreAuthorize` expressions:

```java
@Component("groupAuth")
@Profile("admin-ui")
public class GroupAuthorizationHelper {

    /**
     * Returns true if the current user has the given role in the given group.
     */
    public boolean hasGroupRole(Authentication authentication,
                                String groupId, String role) {
        return authentication.getAuthorities().stream()
                .filter(GroupRoleAuthority.class::isInstance)
                .map(GroupRoleAuthority.class::cast)
                .anyMatch(a -> a.getGroup().equalsIgnoreCase(groupId)
                        && a.getRole().equalsIgnoreCase(role));
    }

    /**
     * Returns true if the user has any of the given roles in the group.
     */
    public boolean hasAnyGroupRole(Authentication authentication,
                                   String groupId, String... roles) {
        Set<String> roleSet = Set.of(roles);
        return authentication.getAuthorities().stream()
                .filter(GroupRoleAuthority.class::isInstance)
                .map(GroupRoleAuthority.class::cast)
                .anyMatch(a -> a.getGroup().equalsIgnoreCase(groupId)
                        && roleSet.stream().anyMatch(r ->
                                r.equalsIgnoreCase(a.getRole())));
    }
}
```

### 3.5 Role Constants

```java
public final class AdminRoles {

    public static final String ADMIN = "admin";
    public static final String OPERATOR = "operator";
    public static final String VIEWER = "viewer";

    // ── Group-scoped SpEL expressions ───────────────────────────────────

    /** Admin role within the group from the path variable. */
    public static final String HAS_GROUP_ADMIN =
        "@groupAuth.hasGroupRole(authentication, #groupId, 'admin')";

    /** Admin or operator within the group. */
    public static final String HAS_GROUP_ADMIN_OR_OPERATOR =
        "@groupAuth.hasAnyGroupRole(authentication, #groupId, 'admin', 'operator')";

    /** Admin or viewer within the group. */
    public static final String HAS_GROUP_ADMIN_OR_VIEWER =
        "@groupAuth.hasAnyGroupRole(authentication, #groupId, 'admin', 'viewer')";

    /** Any role in the group (authenticated member). */
    public static final String IS_GROUP_MEMBER =
        "@groupAuth.hasAnyGroupRole(authentication, #groupId, 'admin', 'operator', 'viewer')";

    private AdminRoles() {}
}
```

### 3.6 Controller Usage

Every group-scoped endpoint includes `{groupId}` in the path:

```java
@RestController
@RequestMapping("/admin/api/v1/groups/{groupId}/devices")
@RequiredArgsConstructor
public class AdminDeviceController {

    private final AdminDeviceService service;

    @GetMapping
    @PreAuthorize(AdminRoles.HAS_GROUP_ADMIN_OR_OPERATOR)
    public ResponseEntity<PageResponse<AdminDeviceListDto>> list(
            @PathVariable String groupId,
            @ParameterObject @PageableDefault(size = 20) Pageable pageable) {
        return ResponseEntity.ok(service.search(groupId, pageable));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize(AdminRoles.HAS_GROUP_ADMIN)
    public ResponseEntity<Void> delete(
            @PathVariable String groupId,
            @PathVariable UUID id) {
        service.delete(groupId, id);
        return ResponseEntity.noContent().build();
    }
}
```

> **Key:** The `#groupId` in the SpEL expression binds to the `@PathVariable String groupId` method parameter. Spring Security resolves it automatically via `@EnableMethodSecurity`.

### 3.7 Service Layer — Enforce Tenant Isolation

Even with correct authorization, **always filter data by group** to prevent cross-tenant data leakage:

```java
@Service
@RequiredArgsConstructor
public class AdminDeviceService {

    private final DeviceRepository repo;

    public PageResponse<AdminDeviceListDto> search(String groupId, Pageable pageable) {
        // groupId is part of the WHERE clause — not just the auth check
        Page<Device> page = repo.findByGroupId(groupId, pageable);
        return PageResponse.from(page.map(AdminDeviceListDto::from));
    }

    public void delete(String groupId, UUID deviceId) {
        Device device = repo.findByIdAndGroupId(deviceId, groupId)
                .orElseThrow(() -> new NotFoundException("Device not found"));
        repo.delete(device);
    }
}
```

---

## 4. Database Schema Change

Add a `group_id` column to every group-scoped table:

```sql
ALTER TABLE car_device ADD COLUMN group_id VARCHAR(100) NOT NULL;
CREATE INDEX idx_car_device_group ON car_device (group_id);

-- Repeat for other group-scoped tables
```

All queries on group-scoped tables **must** include `group_id` in the `WHERE` clause.

---

## 5. API Design

### 5.1 URL Pattern

```
/admin/api/v1/groups/{groupId}/devices
/admin/api/v1/groups/{groupId}/devices/{id}
/admin/api/v1/groups/{groupId}/conversations
/admin/api/v1/groups/{groupId}/moderation/forbidden-words
```

Group-scoped endpoints are nested under `/groups/{groupId}`. Global endpoints (e.g. system health) remain at `/admin/api/v1/system`.

### 5.2 Listing Groups for the Current User

Add an endpoint that returns the groups the user belongs to (extracted from the JWT):

```java
@GetMapping("/admin/api/v1/groups")
public List<GroupInfo> listMyGroups(Authentication authentication) {
    Map<String, Set<String>> grouped = authentication.getAuthorities().stream()
            .filter(GroupRoleAuthority.class::isInstance)
            .map(GroupRoleAuthority.class::cast)
            .collect(Collectors.groupingBy(
                    GroupRoleAuthority::getGroup,
                    Collectors.mapping(GroupRoleAuthority::getRole,
                            Collectors.toSet())));

    return grouped.entrySet().stream()
            .map(e -> new GroupInfo(e.getKey(), e.getValue()))
            .toList();
}
```

The frontend uses this to render a group switcher.

---

## 6. Frontend Integration

### 6.1 Group Context

Store the active group in application state (e.g. Zustand/Pinia store). Every API call includes the `groupId` in the URL path.

### 6.2 Permission Checks (CASL)

Build CASL abilities from the `group_roles` claim in the decoded JWT:

```typescript
function buildAbility(groupRoles: Record<string, string[]>, activeGroup: string) {
    const { can, build } = new AbilityBuilder(createMongoAbility);
    const roles = groupRoles[activeGroup] ?? [];

    if (roles.includes('admin')) {
        can('manage', 'all');
    }
    if (roles.includes('operator')) {
        can('read', 'all');
        can('update', 'Device');
    }
    if (roles.includes('viewer')) {
        can('read', 'all');
    }

    return build();
}
```

Rebuild abilities whenever the user switches groups.

---

## 7. Testing

### 7.1 Unit Test for the Converter

```java
@Test
void extractsGroupScopedAuthorities() {
    Jwt jwt = Jwt.withTokenValue("token")
            .header("alg", "RS256")
            .claim("sub", "user-1")
            .claim("group_roles", Map.of(
                    "acme-corp", List.of("admin"),
                    "globex", List.of("operator", "viewer")))
            .build();

    var token = converter.convert(jwt);

    assertThat(token.getAuthorities())
            .extracting(GrantedAuthority::getAuthority)
            .containsExactlyInAnyOrder(
                    "ROLE_ACME-CORP_ADMIN",
                    "ROLE_GLOBEX_OPERATOR",
                    "ROLE_GLOBEX_VIEWER");
}
```

### 7.2 Controller Test with MockJwt

```java
@Test
void operatorCannotDeleteDevice() throws Exception {
    mockMvc.perform(delete("/admin/api/v1/groups/acme-corp/devices/{id}", deviceId)
            .with(jwt().authorities(new GroupRoleAuthority("acme-corp", "operator"))))
            .andExpect(status().isForbidden());
}

@Test
void adminCanDeleteDeviceInOwnGroup() throws Exception {
    mockMvc.perform(delete("/admin/api/v1/groups/acme-corp/devices/{id}", deviceId)
            .with(jwt().authorities(new GroupRoleAuthority("acme-corp", "admin"))))
            .andExpect(status().isNoContent());
}

@Test
void adminInGroupACannotDeleteDeviceInGroupB() throws Exception {
    mockMvc.perform(delete("/admin/api/v1/groups/globex/devices/{id}", deviceId)
            .with(jwt().authorities(new GroupRoleAuthority("acme-corp", "admin"))))
            .andExpect(status().isForbidden());
}
```

---

## 8. Migration Checklist

- [ ] **Keycloak:** Create top-level groups for each org/tenant
- [ ] **Keycloak:** Create sub-groups per role (e.g. `acme-corp/acme-corp-admins`)
- [ ] **Keycloak:** Assign client roles to sub-groups
- [ ] **Keycloak:** Deploy the protocol mapper JAR to `providers/` and run `kc.sh build` (§2.5)
- [ ] **Keycloak:** Restart Keycloak and add the mapper to your client's dedicated scope
- [ ] **Keycloak:** Verify the `group_roles` claim appears in the token (use the Evaluate tab)
- [ ] **Backend:** Add `GroupRoleAuthority` class
- [ ] **Backend:** Update `AdminJwtAuthenticationConverter` to parse `group_roles`
- [ ] **Backend:** Add `GroupAuthorizationHelper` bean
- [ ] **Backend:** Update `AdminRoles` constants to use group-scoped SpEL
- [ ] **Backend:** Add `group_id` column to group-scoped tables (Flyway migration)
- [ ] **Backend:** Refactor endpoints to include `{groupId}` in URL path
- [ ] **Backend:** Ensure service-layer queries always filter by `group_id`
- [ ] **Backend:** Add `/groups` endpoint for listing user's groups
- [ ] **Frontend:** Decode `group_roles` from JWT and build per-group CASL abilities
- [ ] **Frontend:** Add group switcher UI
- [ ] **Frontend:** Prefix all group-scoped API calls with `/groups/{groupId}`
- [ ] **Tests:** Unit tests for converter, controller integration tests for cross-group denial

---

## 9. Security Considerations

| Concern | Mitigation |
|---|---|
| Group slug injection | Validate `groupId` against a strict pattern (`^[a-z0-9-]{1,100}$`) at the controller layer |
| Cross-tenant data leakage | Service layer always includes `group_id` in queries — authorization alone is not enough |
| JWT size bloat | Only include groups for the requesting client; paginate if user belongs to 50+ groups |
| Token replay across groups | `groupId` is in the URL path and checked against the token's `group_roles` — a valid token for group A won't authorize group B |
| Privilege escalation via sub-group self-add | Keycloak group management must be restricted to realm admins; application users cannot modify their own group memberships |

---

## 10. Alternative: Keycloak Organizations

Keycloak 26+ ships a GA **Organizations** feature that provides built-in multi-tenancy with organization-scoped groups, role mappings, and token claims — potentially replacing the custom group/sub-group approach in this document. See [group-scoped-roles-organizations-approach.md](group-scoped-roles-organizations-approach.md) for a full comparison and implementation guide using Organizations.
