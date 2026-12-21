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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReviewEventCodecTest {

  private final UUID doc = UUID.randomUUID();
  private final UUID actor = UUID.randomUUID();
  private final UUID other = UUID.randomUUID();
  private final Instant at = Instant.parse("2026-12-21T20:15:30.123456Z");

  @Test
  @DisplayName("every kind of review event survives the job payload unchanged")
  void roundTripsEveryKind() {
    List<ReviewEvent> events =
        List.of(
            new ReviewEvent.ParticipantAdded(doc, actor, other, null),
            new ReviewEvent.ParticipantAdded(doc, actor, null, other),
            new ReviewEvent.AnnotationCreated(doc, actor, other),
            new ReviewEvent.AnnotationDecided(doc, actor, other, true),
            new ReviewEvent.AnnotationDismissed(doc, actor, other),
            new ReviewEvent.CommentAdded(doc, actor, other, UUID.randomUUID()),
            new ReviewEvent.VersionUploaded(doc, actor, 3),
            new ReviewEvent.WorkflowChanged(doc, actor, "IN_REVIEW", "FINALIZED", true),
            new ReviewEvent.ReviewDeleted(
                doc, actor, other, "Master \"services\" agreement", true));

    for (ReviewEvent event : events) {
      ReviewEventCodec.Stored stored = ReviewEventCodec.decode(ReviewEventCodec.encode(event, at));
      assertThat(stored.event()).isEqualTo(event);
      assertThat(stored.occurredAt()).isEqualTo(at);
    }
  }

  @Test
  @DisplayName("the stored kind is a name of its own, not the Java class name")
  void storesAStableKind() {
    String payload =
        ReviewEventCodec.encode(new ReviewEvent.CommentAdded(doc, actor, other, other), at);

    assertThat(payload).contains("\"kind\":\"comment-added\"").doesNotContain("CommentAdded");
  }

  @Test
  @DisplayName("a payload written by hand in the stored shape reads back (the shape is a contract)")
  void readsTheDocumentedShape() {
    String payload =
        "{\"kind\":\"version-uploaded\",\"occurredAt\":\"2026-12-21T20:15:30Z\","
            + "\"event\":{\"documentId\":\""
            + doc
            + "\",\"actorId\":\""
            + actor
            + "\",\"versionNumber\":2}}";

    assertThat(ReviewEventCodec.decode(payload).event())
        .isEqualTo(new ReviewEvent.VersionUploaded(doc, actor, 2));
  }

  @Test
  @DisplayName("a field added by a newer release is ignored, not a reason to fail the job")
  void ignoresUnknownFields() {
    String payload =
        "{\"kind\":\"version-uploaded\",\"occurredAt\":\"2026-12-21T20:15:30Z\",\"origin\":\"x\","
            + "\"event\":{\"documentId\":\""
            + doc
            + "\",\"actorId\":\""
            + actor
            + "\",\"versionNumber\":2,\"addedLater\":true}}";

    assertThat(ReviewEventCodec.decode(payload).event())
        .isEqualTo(new ReviewEvent.VersionUploaded(doc, actor, 2));
  }

  @Test
  @DisplayName("an unknown kind fails loudly instead of dropping the notification")
  void rejectsUnknownKind() {
    assertThatThrownBy(
            () ->
                ReviewEventCodec.decode(
                    "{\"kind\":\"nope\",\"occurredAt\":\"2026-12-21T20:15:30Z\",\"event\":{}}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("nope");
  }

  @Test
  @DisplayName("malformed payloads fail with IllegalArgumentException")
  void rejectsMalformed() {
    assertThatThrownBy(() -> ReviewEventCodec.decode("not json"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                ReviewEventCodec.decode(
                    "{\"kind\":\"version-uploaded\",\"occurredAt\":\"yesterday\",\"event\":{}}"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                ReviewEventCodec.decode(
                    "{\"kind\":\"version-uploaded\",\"occurredAt\":\"2026-12-21T20:15:30Z\"}"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
