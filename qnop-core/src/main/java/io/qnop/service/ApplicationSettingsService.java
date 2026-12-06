/*
 * Copyright (c) 2026-present devtank42 GmbH
 *
 * This file is part of qnop (Qualified Notes on Papers).
 *
 * qnop is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 *
 * qnop is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with qnop. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package io.qnop.service;

import io.qnop.entity.ApplicationSetting;
import io.qnop.entity.AuditEvent;
import io.qnop.repository.ApplicationSettingRepository;
import io.qnop.repository.AuditEventRepository;
import io.qnop.security.SecretDecryptionException;
import io.qnop.service.limits.FeatureDisabledException;
import io.qnop.service.limits.FeatureToggleProperties;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runtime access to the global application settings (issue #16). Reads are served lock-free from an
 * immutable snapshot held in an {@link java.util.concurrent.atomic.AtomicReference}; the snapshot
 * is rebuilt after a write commits ({@code afterCommit}), and registered {@link
 * SettingsChangeListener} beans are then notified of the changed keys.
 *
 * <p>The snapshot holds <em>effective, decrypted</em> values (so consumers like the mail subsystem
 * get the plaintext SMTP password); secrets are encrypted on write and re-masked only for the admin
 * API view ({@link #describeAll()}). The registry ({@link ApplicationSettingKey}) is authoritative
 * for keys, types and defaults; the DB rows (issue #13) are the persisted projection.
 */
@Service
public class ApplicationSettingsService {

  /** Attempts for an optimistic-locking write before giving up (issue #47). */
  /** SYSTEM audit event for a changed application setting (issue #718). */
  private static final String AUDIT_SETTING_UPDATED = "settings.updated";

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private static final Logger log = LoggerFactory.getLogger(ApplicationSettingsService.class);

  private static final int MAX_WRITE_ATTEMPTS = 3;

  private final ApplicationSettingRepository repository;
  private final TextEncryptor textEncryptor;
  private final ConfigurationKeyRedactor redactor;
  private final List<SettingsChangeListener> listeners;
  private final TransactionTemplate transactionTemplate;
  private final FeatureToggleProperties features;
  private final AuditEventRepository auditEvents;
  private final ClusterCacheInvalidation invalidation;

  private final java.util.concurrent.atomic.AtomicReference<Map<ApplicationSettingKey, String>>
      snapshot = new java.util.concurrent.atomic.AtomicReference<>(Map.of());

  public ApplicationSettingsService(
      ApplicationSettingRepository repository,
      TextEncryptor textEncryptor,
      ConfigurationKeyRedactor redactor,
      List<SettingsChangeListener> listeners,
      PlatformTransactionManager transactionManager,
      FeatureToggleProperties features,
      AuditEventRepository auditEvents,
      ClusterCacheInvalidation invalidation) {
    this.repository = repository;
    this.textEncryptor = textEncryptor;
    this.redactor = redactor;
    this.listeners = listeners;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    this.features = features;
    this.auditEvents = auditEvents;
    this.invalidation = invalidation;
  }

  @PostConstruct
  void init() {
    // Changes committed by another instance (issue #1029, ADR-0067). Registered before the first
    // build, so a change committed in between is picked up by the first poll.
    invalidation.register(ClusterCacheInvalidation.APPLICATION_SETTINGS, this::reloadChanged);
    reload();
  }

  /**
   * Rebuilds the snapshot. Serialised with {@link #reloadChanged}, so the poll thread's rebuild and
   * this instance's own after-commit rebuild cannot finish out of order and leave an older snapshot
   * in place.
   */
  public synchronized void reload() {
    snapshot.set(buildSnapshot());
  }

  /**
   * Rebuilds the snapshot and notifies the listeners of the keys whose effective value changed —
   * the path for a change another instance committed. Nothing changed (this instance's own write,
   * already applied after its commit), nothing is notified.
   */
  synchronized void reloadChanged() {
    Map<ApplicationSettingKey, String> previous = snapshot.get();
    Map<ApplicationSettingKey, String> current = buildSnapshot();
    snapshot.set(current);
    Set<ApplicationSettingKey> changed = EnumSet.noneOf(ApplicationSettingKey.class);
    for (ApplicationSettingKey key : ApplicationSettingKey.values()) {
      if (!Objects.equals(previous.get(key), current.get(key))) {
        changed.add(key);
      }
    }
    if (!changed.isEmpty()) {
      listeners.forEach(listener -> listener.onSettingsChanged(changed));
    }
  }

  /**
   * The value as stored right now, read from the database rather than the snapshot. For decisions
   * that cannot be undone — a scheduled purge deletes data — where even the bounded delay of the
   * snapshot (ADR-0067) is not acceptable. Not for sensitive keys.
   */
  public int getIntegerFresh(ApplicationSettingKey key) {
    if (key.isSensitive()) {
      throw new IllegalArgumentException("Fresh reads are not for sensitive settings: " + key);
    }
    // The same resolution as the snapshot: a row's value, or the registry default without a row.
    ApplicationSetting row = repository.findById(key.getKey()).orElse(null);
    return parseIntSetting(
        key.getKey(), row != null ? row.getSettingValue() : key.getDefaultValue());
  }

  private Map<ApplicationSettingKey, String> buildSnapshot() {
    Map<String, ApplicationSetting> rows = new HashMap<>();
    repository.findAll().forEach(row -> rows.put(row.getSettingKey(), row));

    Map<ApplicationSettingKey, String> resolved = new EnumMap<>(ApplicationSettingKey.class);
    for (ApplicationSettingKey key : ApplicationSettingKey.values()) {
      ApplicationSetting row = rows.get(key.getKey());
      String value = row != null ? row.getSettingValue() : key.getDefaultValue();
      resolved.put(key, decryptIfSecret(key, value));
    }
    return Collections.unmodifiableMap(resolved);
  }

  // --- typed reads -----------------------------------------------------------

  public String getString(ApplicationSettingKey key) {
    return snapshot.get().get(key);
  }

  public int getInteger(ApplicationSettingKey key) {
    return parseIntSetting(key.getKey(), snapshot.get().get(key));
  }

  public boolean getBoolean(ApplicationSettingKey key) {
    return Boolean.parseBoolean(snapshot.get().get(key));
  }

  /**
   * Parses an integer setting, failing with a clear, key-named message instead of an opaque {@link
   * NullPointerException}/{@link NumberFormatException} when the value is absent, blank or
   * non-numeric (issue #340). A null/blank value here means the key has no usable value (no row and
   * no numeric default) — a configuration error the caller cannot recover from.
   */
  static int parseIntSetting(String keyName, String value) {
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          "Setting '" + keyName + "' has no value to read as an integer.");
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      throw new IllegalStateException(
          "Setting '" + keyName + "' is not a valid integer: '" + value + "'.", e);
    }
  }

  /** All settings with their (redacted) current values, for the admin API. */
  /**
   * Self-registration as it actually applies: the administrator's setting <em>and</em> the
   * deployment's permission to offer it at all (issue #681).
   *
   * <p>One method because two callers need the same answer — the registration endpoint and the
   * public config that decides whether a sign-up link appears. Two independent {@code &&}s would
   * have been one refactor away from a deployment that hides the link and still accepts
   * registrations, or the reverse.
   */
  public boolean selfRegistrationEnabled() {
    return features.isEnabled(FeatureDisabledException.Feature.SELF_REGISTRATION)
        && getBoolean(ApplicationSettingKey.AUTH_SELF_REGISTRATION_ENABLED);
  }

  public List<SettingDescriptor> describeAll() {
    Map<ApplicationSettingKey, String> current = snapshot.get();
    List<SettingDescriptor> descriptors = new ArrayList<>();
    for (ApplicationSettingKey key : ApplicationSettingKey.values()) {
      Optional<FeatureDisabledException.Feature> governing = key.governedBy();
      boolean available = governing.map(features::isEnabled).orElse(true);
      // Tracking is the one group that disappears rather than greying out
      // (issue #681). The difference is what an administrator gains from
      // seeing it: an upload limit they cannot raise still answers "why was my
      // file refused", while a tracking endpoint they cannot change tells them
      // nothing they can act on — and it is the operator's arrangement, not
      // theirs. It keeps working; it is simply not their screen.
      if (!available && governing.get() == FeatureDisabledException.Feature.USAGE_TRACKING) {
        continue;
      }
      descriptors.add(
          new SettingDescriptor(
              key.getKey(),
              redactor.redact(key, current.get(key)),
              key.getType().name(),
              key.getDescription(),
              key.isSensitive(),
              key.getEnumOptions(),
              // Same lookup the write guard uses (issues #678/#681), so what the
              // screen offers and what the endpoint accepts cannot drift apart.
              available));
    }
    return descriptors;
  }

  /**
   * Records a settings change in the SYSTEM audit stream (issue #718).
   *
   * <p>Written inside the same transaction as the change, so a rolled-back write leaves no entry
   * claiming something happened.
   *
   * <p>Only real changes are recorded. Saving a form re-sends every field it holds, and an audit
   * that logs a hundred no-ops per visit buries the one entry somebody came to find.
   *
   * <p>A sensitive value is recorded as having changed, with neither the old nor the new value. The
   * snapshot holds decrypted secrets, so writing them here would turn the audit trail — a page
   * administrators read — into the least protected copy of the SMTP password in the system.
   */
  private void audit(ApplicationSettingKey key, String previous, String next, UUID actor) {
    if (key.isSensitive()) {
      auditEvents.save(
          AuditEvent.system(AUDIT_SETTING_UPDATED, actor, detail(key.getKey(), null, null, true)));
      return;
    }
    if (Objects.equals(previous, next)) {
      return;
    }
    auditEvents.save(
        AuditEvent.system(
            AUDIT_SETTING_UPDATED, actor, detail(key.getKey(), previous, next, false)));
  }

  /** The detail payload, built rather than concatenated: a setting value may contain anything. */
  private static String detail(String key, String previous, String next, boolean secret) {
    ObjectNode node = MAPPER.createObjectNode();
    node.put("key", key);
    node.put("secret", secret);
    if (!secret) {
      node.put("previous", previous);
      node.put("next", next);
    }
    return node.toString();
  }

  // --- writes ----------------------------------------------------------------

  /**
   * Applies a partial set of changes ({@code key -> raw value}). Every value is validated first,
   * outside the write transaction; unknown keys and invalid values are collected and rejected
   * together via {@link SettingsValidationException} so the caller can flag every bad field at
   * once, before anything is written. A {@link ConfigurationKeyRedactor#MASK} value for a sensitive
   * key means "unchanged". The snapshot refresh and listener notifications run after the write
   * commits.
   *
   * <p>The write of the validated changes runs in its own transaction; an optimistic-locking
   * conflict (a concurrent edit of the same setting, guarded by {@link ApplicationSetting}'s
   * {@code @Version}) retries the whole write up to {@value #MAX_WRITE_ATTEMPTS} times so the
   * losing writer re-reads the current row rather than clobbering it (issue #47).
   *
   * @param changes raw key/value pairs to apply
   * @param actor the editing user's id, or {@code null} when unattributed (wired in issue #17)
   */
  public void update(Map<String, String> changes, UUID actor) {
    requireGovernedKeysAreAvailable(changes);
    Map<ApplicationSettingKey, String> resolved = resolveAndValidate(changes);
    if (resolved.isEmpty()) {
      return;
    }
    OptimisticRetry.execute(
        MAX_WRITE_ATTEMPTS,
        () -> transactionTemplate.executeWithoutResult(status -> writeResolved(resolved, actor)));
  }

  /**
   * Resolves each change to a known key and validates its value, collecting <em>all</em>
   * field-level violations before failing so the admin UI can flag every bad field at once. Mask
   * sentinels for sensitive keys are dropped (left unchanged). Throws {@link
   * SettingsValidationException} if anything is invalid. Pure, DB-free work — runs outside the
   * write transaction and is never retried.
   */
  /**
   * Refuses a patch that touches a setting this deployment governs (issues #678/#681).
   *
   * <p>Selective, because this endpoint carries every application setting and only some groups are
   * governed. Which ones is the registry's answer ({@link ApplicationSettingKey#governedBy}), not a
   * condition maintained here, so a new key joins its group by being declared.
   *
   * <p>Before validation on purpose: a governed field would otherwise answer 400 or 403 depending
   * on whether the value the caller was not allowed to set happened to be well-formed. "You cannot
   * change this" is the more fundamental answer, and it does not depend on the value.
   *
   * <p>The whole patch is refused rather than the governed keys quietly dropped — reporting success
   * for a change that did not happen is worse than refusing one the caller could resubmit without
   * the offending key.
   */
  private void requireGovernedKeysAreAvailable(Map<String, String> changes) {
    for (String rawKey : changes.keySet()) {
      Optional<FeatureDisabledException.Feature> governing =
          ApplicationSettingKey.fromKey(rawKey).flatMap(ApplicationSettingKey::governedBy);
      if (governing.isPresent() && !features.isEnabled(governing.get())) {
        throw new FeatureDisabledException(governing.get());
      }
    }
  }

  private Map<ApplicationSettingKey, String> resolveAndValidate(Map<String, String> changes) {
    Map<ApplicationSettingKey, String> resolved = new LinkedHashMap<>();
    List<SettingFieldError> errors = new ArrayList<>();
    for (Map.Entry<String, String> entry : changes.entrySet()) {
      Optional<ApplicationSettingKey> match = ApplicationSettingKey.fromKey(entry.getKey());
      if (match.isEmpty()) {
        errors.add(
            new SettingFieldError(
                entry.getKey(), "unknown setting key", FieldErrorCode.UNKNOWN_SETTING, Map.of()));
        continue;
      }
      ApplicationSettingKey key = match.get();
      String value = entry.getValue();
      if (key.isSensitive() && redactor.isMask(value)) {
        continue; // sentinel: leave the stored secret untouched
      }
      try {
        ValueValidator.validate(key, value);
      } catch (SettingValidationException e) {
        errors.add(SettingFieldError.of(e));
        continue;
      }
      resolved.put(key, value);
    }
    if (!errors.isEmpty()) {
      throw new SettingsValidationException(errors);
    }
    return resolved;
  }

  private void writeResolved(Map<ApplicationSettingKey, String> resolved, UUID actor) {
    Set<ApplicationSettingKey> changed = EnumSet.noneOf(ApplicationSettingKey.class);
    for (Map.Entry<ApplicationSettingKey, String> entry : resolved.entrySet()) {
      ApplicationSettingKey key = entry.getKey();
      ApplicationSetting row =
          repository
              .findById(key.getKey())
              .orElseGet(() -> new ApplicationSetting(key.getKey(), null, key.getType()));
      String previous = row.getSettingValue();
      row.setSettingValue(encryptIfSecret(key, entry.getValue()));
      row.setValueType(key.getType());
      row.setUpdatedBy(actor);
      repository.save(row);
      changed.add(key);
      audit(key, previous, entry.getValue(), actor);
    }
    if (!changed.isEmpty()) {
      // Every other instance reloads within one poll interval of the commit (issue #1029).
      invalidation.invalidate(ClusterCacheInvalidation.APPLICATION_SETTINGS);
      refreshAfterCommit(changed);
    }
  }

  private void refreshAfterCommit(Set<ApplicationSettingKey> changed) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              notifyChanged(changed);
            }
          });
    } else {
      notifyChanged(changed);
    }
  }

  private void notifyChanged(Set<ApplicationSettingKey> changed) {
    reload();
    listeners.forEach(listener -> listener.onSettingsChanged(changed));
  }

  private String encryptIfSecret(ApplicationSettingKey key, String value) {
    if (key.isSensitive() && value != null && !value.isBlank()) {
      return textEncryptor.encrypt(value);
    }
    return value;
  }

  /**
   * Decrypts a stored secret for the snapshot. A value no configured key can decrypt (issue #927)
   * is treated as unset — with a loud, value-free error — instead of failing the snapshot build,
   * which would refuse to boot the instance (or break every later settings write) over one setting.
   * The stored ciphertext is left as it is: restoring the right key recovers it, and an
   * administrator can simply enter the secret again. The startup re-encryption pass also records it
   * in the SYSTEM audit trail.
   */
  private String decryptIfSecret(ApplicationSettingKey key, String value) {
    if (key.isSensitive() && value != null && !value.isBlank()) {
      try {
        return textEncryptor.decrypt(value);
      } catch (SecretDecryptionException e) {
        log.error(
            "Setting '{}' could not be decrypted with any configured encryption key and is treated"
                + " as unset: {}",
            key.getKey(),
            e.getMessage());
        return null;
      }
    }
    return value;
  }

  /**
   * A self-contained, web-safe view of one setting — no entity types reach the web layer. {@code
   * allowedValues} lists the permitted options for {@code ENUM}-typed settings (empty otherwise) so
   * the admin UI can render a dropdown straight from the contract.
   */
  public record SettingDescriptor(
      String key,
      String value,
      String type,
      String description,
      boolean sensitive,
      List<String> allowedValues,
      boolean editable) {}

  // retained for symmetry with values()/keys() callers
  static List<ApplicationSettingKey> allKeys() {
    return Arrays.asList(ApplicationSettingKey.values());
  }
}
