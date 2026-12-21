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
package io.qnop.service.event;

import io.qnop.entity.Document;
import io.qnop.observability.metrics.ReviewEventMeters;
import io.qnop.observability.metrics.ReviewEventMeters.Type;
import io.qnop.repository.DocumentRepository;
import io.qnop.service.job.JobEnqueuer;
import io.qnop.service.job.JobHandler;
import io.qnop.service.review.ReviewEvent;
import io.qnop.service.review.ReviewEventCodec;
import io.qnop.spi.event.PublishedEvent;
import io.qnop.spi.event.PublishedEventListener;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Bridges the internal {@link ReviewEvent} stream to the published catalogue (issue #685,
 * ADR-0059), through the durable job queue (issue #1058, ADR-0033).
 *
 * <p>The event is stored as a job in the transaction that raised it (outbox), so a rolled-back
 * action is never announced and a committed one survives its instance stopping; the job runs right
 * after the commit, never on the request thread. Each listener is wrapped so one that throws costs
 * itself, never its siblings or the action; a listener's failure is counted and not retried, since
 * a retry would repeat the event to the listeners that did take it. With no registered listener
 * (the Community default) nothing is stored at all.
 *
 * <p><strong>Anonymity (ADR-0038):</strong> in an anonymous review the actor's identity never
 * enters the published stream — {@code actorId} is nulled before any listener hears the event. The
 * flag is read from the document (or carried by {@link ReviewEvent.ReviewDeleted}, whose subject no
 * longer exists); a document that cannot be loaded is treated as anonymous, erring on the side of
 * silence.
 */
@Component
public class PublishedEventDispatcher implements JobHandler {

  /** The job type; stored in queued rows, so never renamed. */
  public static final String TYPE = "review.published-event";

  private static final Logger log = LoggerFactory.getLogger(PublishedEventDispatcher.class);

  private final List<PublishedEventListener> listeners;
  private final DocumentRepository documents;
  private final ReviewEventMeters meters;
  private final JobEnqueuer jobs;

  public PublishedEventDispatcher(
      List<PublishedEventListener> listeners,
      DocumentRepository documents,
      ReviewEventMeters meters,
      JobEnqueuer jobs) {
    this.listeners = List.copyOf(listeners);
    this.documents = documents;
    this.meters = meters;
    this.jobs = jobs;
  }

  /** The event's kind as a meter tag; exhaustive, so a new event cannot go uncounted. */
  private static Type typeOf(ReviewEvent event) {
    return switch (event) {
      case ReviewEvent.ParticipantAdded e -> Type.PARTICIPANT_ADDED;
      case ReviewEvent.AnnotationCreated e -> Type.ANNOTATION_CREATED;
      case ReviewEvent.AnnotationDecided e -> Type.ANNOTATION_DECIDED;
      case ReviewEvent.AnnotationDismissed e -> Type.ANNOTATION_DISMISSED;
      case ReviewEvent.CommentAdded e -> Type.COMMENT_ADDED;
      case ReviewEvent.VersionUploaded e -> Type.VERSION_UPLOADED;
      case ReviewEvent.WorkflowChanged e -> Type.WORKFLOW_CHANGED;
      case ReviewEvent.ReviewDeleted e -> Type.REVIEW_DELETED;
    };
  }

  private boolean isAnonymous(ReviewEvent event) {
    if (event instanceof ReviewEvent.ReviewDeleted deleted) {
      return deleted.anonymous();
    }
    return documents.findById(event.documentId()).map(Document::isAnonymous).orElse(true);
  }

  /**
   * Counts the event on the thread that committed it (issue #962), not in the delivery job: what
   * happened in reviews is worth seeing where nothing listens at all.
   */
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void count(ReviewEvent event) {
    meters.committed(typeOf(event));
  }

  /** Runs where the event is published — inside the action's transaction, so both commit as one. */
  @EventListener
  public void on(ReviewEvent event) {
    if (listeners.isEmpty()) {
      return;
    }
    jobs.enqueueAndRunAfterCommit(TYPE, ReviewEventCodec.encode(event, Instant.now()));
  }

  @Override
  public String type() {
    return TYPE;
  }

  /** Delivers a stored event to every listener; anonymity is read now, when it is delivered. */
  @Override
  public void handle(String payload) {
    if (listeners.isEmpty()) {
      return; // queued by an instance that had listeners; this one has none to tell
    }
    ReviewEventCodec.Stored stored = ReviewEventCodec.decode(payload);
    ReviewEvent event = stored.event();
    Type type = typeOf(event);
    PublishedEvent published =
        PublishedEventMapper.map(event, stored.occurredAt(), isAnonymous(event));
    for (PublishedEventListener listener : listeners) {
      try {
        listener.on(published);
      } catch (RuntimeException ex) {
        meters.listenerFailed(type);
        log.warn(
            "published-event listener {} failed for {} on document {}",
            listener.getClass().getName(),
            published.type(),
            published.documentId(),
            ex);
      }
    }
  }
}
