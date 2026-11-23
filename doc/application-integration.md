# Consuming the claim

Application-side code that turns `group_roles` into authorization decisions. Spring Security 6
on the server, CASL on the front end. This code belongs to your application, not to the plugin.

## 1. Authority model

Keep the tenant and the role as two values. Do not flatten them into one string authority:

- `hasRole("ACME-CORP_ADMIN")` cannot distinguish group `acme` + role `corp-admin` from group
  `acme-corp` + role `admin`.
- Group slugs contain `-`, role names usually contain `_`, and any delimiter you pick can occur
  in one of them.

```java
public final class GroupRoleAuthority implements GrantedAuthority {

    private final String group;
    private final String role;

    public GroupRoleAuthority(String group, String role) {
        this.group = group;
        this.role = role;
    }

    /** Composite key, for logs and debugging only — not for hasAuthority() checks. */
    @Override
    public String getAuthority() {
        return "GROUP_" + group + ":" + role;
    }

    public String getGroup() { return group; }
    public String getRole() { return role; }
}
```

Authorize through the helper below, which compares the pair.

## 2. JWT converter

```java
@Slf4j
@Component
@RequiredArgsConstructor
public class GroupRolesJwtAuthenticationConverter
        implements Converter<Jwt, AbstractAuthenticationToken> {

    private final GroupRolesProperties properties;

    @Override
    public AbstractAuthenticationToken convert(@NonNull Jwt jwt) {
        Collection<GrantedAuthority> authorities = extractGroupRoles(jwt);
        return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
    }

    private Collection<GrantedAuthority> extractGroupRoles(Jwt jwt) {
        Map<String, Object> groupRoles =
                jwt.getClaimAsMap(properties.getGroupRolesClaimName());

        if (groupRoles == null || groupRoles.isEmpty()) {
            log.debug("No {} claim for subject {}", properties.getGroupRolesClaimName(), jwt.getSubject());
            return List.of();
        }

        List<GrantedAuthority> authorities = new ArrayList<>();
        for (Map.Entry<String, Object> entry : groupRoles.entrySet()) {
            if (!(entry.getValue() instanceof Collection<?> roles)) {
                continue;
            }
            for (Object role : roles) {
                if (role instanceof String name) {
                    authorities.add(new GroupRoleAuthority(entry.getKey(), name));
                }
            }
        }
        return List.copyOf(authorities);
    }
}
```

`getClaimAsMap` returns the claim as decoded JSON; values are `Collection`, not
`List<String>`, which is why the element type is checked.

## 3. Authorization helper

```java
@Component("groupAuth")
public class GroupAuthorizationHelper {

    public boolean hasGroupRole(Authentication authentication, String groupId, String role) {
        return hasAnyGroupRole(authentication, groupId, role);
    }

    public boolean hasAnyGroupRole(Authentication authentication, String groupId, String... roles) {
        if (authentication == null || groupId == null) {
            return false;
        }
        Set<String> wanted = Set.of(roles);

        return authentication.getAuthorities().stream()
                .filter(GroupRoleAuthority.class::isInstance)
                .map(GroupRoleAuthority.class::cast)
                .anyMatch(a -> a.getGroup().equals(groupId) && wanted.contains(a.getRole()));
    }
}
```

Compare exactly, not case-insensitively: the claim is generated from admin-managed data, so two
spellings of the same tenant are two different tenants. Normalise in Keycloak, not in every
service.

## 4. SpEL constants

```java
public final class GroupRoles {

    public static final String HAS_GROUP_ADMIN =
            "@groupAuth.hasGroupRole(authentication, #groupId, 'admin')";

    public static final String HAS_GROUP_ADMIN_OR_OPERATOR =
            "@groupAuth.hasAnyGroupRole(authentication, #groupId, 'admin', 'operator')";

    public static final String IS_GROUP_MEMBER =
            "@groupAuth.hasAnyGroupRole(authentication, #groupId, 'admin', 'operator', 'viewer')";

    private GroupRoles() {}
}
```

**`#groupId` requires parameter names at runtime.** Compile with `-parameters` (Spring Boot's
parent POM does this by default; a plain `maven-compiler-plugin` setup does not). Without it,
Spring cannot resolve the parameter name and the expression fails closed with an error. If you
cannot enable `-parameters`, annotate the parameter with `@P("groupId")`.

```java
@RestController
@RequestMapping("/admin/api/v1/groups/{groupId}/devices")
public class AdminDeviceController {

    private final AdminDeviceService service;

    @GetMapping
    @PreAuthorize(GroupRoles.HAS_GROUP_ADMIN_OR_OPERATOR)
    public PageResponse<AdminDeviceListDto> list(@PathVariable String groupId, Pageable pageable) {
        return service.search(groupId, pageable);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize(GroupRoles.HAS_GROUP_ADMIN)
    public void delete(@PathVariable String groupId, @PathVariable UUID id) {
        service.delete(groupId, id);
    }
}
```

## 5. Enforce the tenant in the data layer

An authorization check on the path variable does not protect you from a query that ignores it.
Every group-scoped table needs the tenant column, and every query must filter on it:

```java
public void delete(String groupId, UUID deviceId) {
    Device device = repository.findByIdAndGroupId(deviceId, groupId)
            .orElseThrow(() -> new NotFoundException("Device not found"));
    repository.delete(device);
}
```

This also turns a cross-tenant attempt into a 404 rather than a 403, which leaks less.

## 6. Tests

```java
@Test
void extractGroupScopedAuthorities() {
    Jwt jwt = Jwt.withTokenValue("token")
            .header("alg", "RS256")
            .claim("sub", "user-1")
            .claim("group_roles", Map.of(
                    "acme-corp", List.of("admin"),
                    "globex", List.of("operator", "viewer")))
            .build();

    assertThat(converter.convert(jwt).getAuthorities())
            .containsExactlyInAnyOrder(
                    new GroupRoleAuthority("acme-corp", "admin"),
                    new GroupRoleAuthority("globex", "operator"),
                    new GroupRoleAuthority("globex", "viewer"));
}
```

`GroupRoleAuthority` needs `equals`/`hashCode` for `containsExactlyInAnyOrder`; implement them on
`(group, role)`. The cross-tenant test is the one that matters most:

```java
@Test
void adminInAcmeCannotDeleteADeviceInGlobex() throws Exception {
    mockMvc.perform(delete("/admin/api/v1/groups/globex/devices/{id}", deviceId)
                    .with(jwt().authorities(new GroupRoleAuthority("acme-corp", "admin"))))
            .andExpect(status().isForbidden());
}
```

## 7. Front end

The SPA already has the claim in its access token; decode it once after login and rebuild
abilities when the user switches tenant.

```ts
function buildAbility(groupRoles: Record<string, string[]>, activeGroup: string) {
  const { can, build } = new AbilityBuilder(createMongoAbility);
  const roles = groupRoles[activeGroup] ?? [];

  if (roles.includes('admin')) can('manage', 'all');
  if (roles.includes('operator')) { can('read', 'all'); can('update', 'Device'); }
  if (roles.includes('viewer')) can('read', 'all');

  return build();
}
```

Three rules keep this honest:

- Treat the client-side ability as UX only. The server re-checks; the front end must never be the
  only check.
- Never use the claim to decide *which* tenant a request targets — the tenant comes from the
  user's active selection, and the server validates it against the claim.
- If the user switches tenant, request data through `/groups/{groupId}/…`; the token does not
  need to be refreshed for the switch.

## 8. Why the converter is not enough on its own

The claim is a snapshot taken at token issuance. If an administrator removes a role, the user
keeps the old claim until the access token expires. If your domain cannot tolerate that window,
shorten the access-token lifespan or use the introspection endpoint, where the mapper adds the
same claim through `TokenIntrospectionTokenMapper`.
