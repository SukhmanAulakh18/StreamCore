package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Identity table access: narrow queries by email or id; the table is not under row-level security. */
@Repository
public class UserRepository {

    public record Account(UUID id, String email, String displayName, String passwordHash) {
        public UserView view() { return new UserView(id, email, displayName); }
    }

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String COLS = "id, email, display_name, password_hash";

    private static Account map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Account(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("display_name"),
                rs.getString("password_hash"));
    }

    public Optional<Account> findByEmail(String email) {
        return jdbc.sql("select " + COLS + " from users where email = :email").param("email", email)
                .query(UserRepository::map).optional();
    }

    public Optional<Account> findById(UUID id) {
        return jdbc.sql("select " + COLS + " from users where id = :id").param("id", id)
                .query(UserRepository::map).optional();
    }

    public boolean anyExist() {
        return jdbc.sql("select exists (select 1 from users)").query(Boolean.class).single();
    }

    /** Returns false if the email is taken. */
    public Optional<Account> insert(String email, String displayName, String passwordHash) {
        return jdbc.sql("insert into users (email, display_name, password_hash) values (:e, :d, :h)"
                        + " on conflict (email) do nothing returning " + COLS)
                .param("e", email).param("d", displayName).param("h", passwordHash)
                .query(UserRepository::map).optional();
    }

    public void updateDisplayName(UUID id, String displayName) {
        jdbc.sql("update users set display_name = :d where id = :id").param("d", displayName).param("id", id).update();
    }

    /** Throws {@link org.springframework.dao.DuplicateKeyException} if another account has the address. */
    public void updateEmail(UUID id, String email) {
        jdbc.sql("update users set email = :e, email_changed = true where id = :id")
                .param("e", email).param("id", id).update();
    }

    /** Whether the owner picked the current address after the account was made. */
    public boolean emailChanged(UUID id) {
        return jdbc.sql("select email_changed from users where id = :id").param("id", id).query(Boolean.class).single();
    }

    public void updatePassword(UUID id, String passwordHash) {
        jdbc.sql("update users set password_hash = :h where id = :id").param("h", passwordHash).param("id", id).update();
    }
}
