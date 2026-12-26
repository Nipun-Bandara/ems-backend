# Identity: roles and the first administrator

## Roles are never self-chosen

`POST /api/auth/register` is public: the gateway lets it through without a token. So it
**never grants roles**. A request that includes a non-empty `roles` list is rejected with
`400 Bad Request` and no account is created. Leaving `roles` out, or sending `null` or `[]`, is
fine, and the new account has no roles.

Roles are granted afterwards by an administrator, through
`PUT /api/users/{userId}/assignment`. That endpoint requires `SYSTEM_ADMIN` or
`DEPARTMENT_HEAD` (`UserServiceImpl.assignRoleAndDepartment`) and publishes
`user.assignment.updated`.

`RegistrationRolesTest` pins this behaviour. The request DTO rejects roles (`@Size(max = 0)`), and
`AuthServiceImpl.register` checks again, for any caller that skips bean validation.

> History: before this change, `register` tried to save any requested roles, `SYSTEM_ADMIN`
> included. On `development` the attempt failed with a 500 from an unrelated Hibernate identity
> clash and rolled back, so no role was ever granted this way. But that was an accident, not a
> check.

## Bootstrapping the first `SYSTEM_ADMIN`

Every role is granted by an existing administrator, so the very first one is created by an
operator with direct access to the identity database. This is a one-off step per environment,
never an API call:

1. Register and verify the account normally (sign-up form, then the emailed link).
2. On the identity database, grant the role:

   ```sql
   INSERT INTO user_roles (role_id, user_id, assigned_at)
   SELECT r.role_id, u.user_id, now()
   FROM roles r JOIN users u ON u.email = :admin_email
   WHERE r.role_name = 'SYSTEM_ADMIN'
   ON CONFLICT DO NOTHING;
   ```

3. Have the user sign in again. Roles are read at login and refresh, so an existing session
   keeps its old roles until then.

That administrator then grants every other role through the assignment endpoint.
