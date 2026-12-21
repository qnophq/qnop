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
package io.qnop.service.review;

import java.time.Instant;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Stores a {@link ReviewEvent} in a job payload and reads it back (issue #1058), so the jobs that
 * deliver its notifications and its published event can run after the committing instance is gone.
 *
 * <p>The stored shape is {@code {"kind": "...", "occurredAt": "...", "event": {...}}}. {@code kind}
 * is a name of its own, not the Java class name, because a payload written by one release is read
 * by the next: renaming a record must not strand the jobs already queued. A new event adds a kind;
 * an existing kind is never renamed or reused.
 */
public final class ReviewEventCodec {

  /** A stored event with the time it was committed. */
  public record Stored(ReviewEvent event, Instant occurredAt) {}

  /**
   * Ignores fields it does not know: a newer release may add one to an event, and an instance of
   * the previous release that runs the job must still read the rest rather than fail it.
   */
  private static final ObjectMapper MAPPER =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  private static final Map<String, Class<? extends ReviewEvent>> KINDS =
      Map.of(
          "participant-added", ReviewEvent.ParticipantAdded.class,
          "annotation-created", ReviewEvent.AnnotationCreated.class,
          "annotation-decided", ReviewEvent.AnnotationDecided.class,
          "annotation-dismissed", ReviewEvent.AnnotationDismissed.class,
          "comment-added", ReviewEvent.CommentAdded.class,
          "version-uploaded", ReviewEvent.VersionUploaded.class,
          "workflow-changed", ReviewEvent.WorkflowChanged.class,
          "review-deleted", ReviewEvent.ReviewDeleted.class);

  private ReviewEventCodec() {}

  /** The stable stored name of an event's kind; exhaustive, so a new event cannot go unnamed. */
  static String kindOf(ReviewEvent event) {
    return switch (event) {
      case ReviewEvent.ParticipantAdded e -> "participant-added";
      case ReviewEvent.AnnotationCreated e -> "annotation-created";
      case ReviewEvent.AnnotationDecided e -> "annotation-decided";
      case ReviewEvent.AnnotationDismissed e -> "annotation-dismissed";
      case ReviewEvent.CommentAdded e -> "comment-added";
      case ReviewEvent.VersionUploaded e -> "version-uploaded";
      case ReviewEvent.WorkflowChanged e -> "workflow-changed";
      case ReviewEvent.ReviewDeleted e -> "review-deleted";
    };
  }

  public static String encode(ReviewEvent event, Instant occurredAt) {
    ObjectNode root = MAPPER.createObjectNode();
    root.put("kind", kindOf(event));
    root.put("occurredAt", occurredAt.toString());
    root.set("event", MAPPER.valueToTree(event));
    try {
      return MAPPER.writeValueAsString(root);
    } catch (JacksonException e) {
      // Our own flat records of ids, numbers and strings: only a code bug fails here.
      throw new IllegalStateException("Failed to store review event " + event, e);
    }
  }

  /**
   * Reads a stored event back. A payload that does not parse can only come from a code bug; it
   * fails loudly, so the job goes FAILED after its retries instead of dropping the notification
   * unseen.
   */
  public static Stored decode(String payload) {
    try {
      JsonNode root = MAPPER.readTree(payload);
      String kind = root.path("kind").asString();
      Class<? extends ReviewEvent> type = KINDS.get(kind);
      if (type == null) {
        throw new IllegalArgumentException("Unknown review event kind: " + kind);
      }
      ReviewEvent event = MAPPER.treeToValue(root.required("event"), type);
      Instant occurredAt = Instant.parse(root.required("occurredAt").asString());
      return new Stored(event, occurredAt);
    } catch (JacksonException | java.time.format.DateTimeParseException e) {
      throw new IllegalArgumentException("Malformed review event payload: " + payload, e);
    }
  }
}
