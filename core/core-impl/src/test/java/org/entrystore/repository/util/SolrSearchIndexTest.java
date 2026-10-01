/*
 * Copyright (c) 2007-2026 MetaSolutions AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.entrystore.repository.util;

import com.github.benmanes.caffeine.cache.Cache;
import org.apache.solr.client.solrj.RemoteSolrException;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.request.SolrQuery;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrDocumentList;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.SolrParams;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.entrystore.AuthorizationException;
import org.entrystore.Context;
import org.entrystore.ContextManager;
import org.entrystore.Entry;
import org.entrystore.EntryType;
import org.entrystore.PrincipalManager;
import org.entrystore.PrincipalManager.AccessProperty;
import org.entrystore.SearchIndex.ReindexResult;
import org.entrystore.User;
import org.entrystore.config.Config;
import org.entrystore.impl.LocalMetadataWrapper;
import org.entrystore.repository.CorruptEntryException;
import org.entrystore.repository.RepositoryException;
import org.entrystore.repository.RepositoryManager;
import org.entrystore.repository.config.PropertiesConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.apache.solr.client.solrj.response.FacetField;
import org.apache.solr.common.SolrException;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import javax.xml.datatype.DatatypeFactory;
import javax.xml.datatype.XMLGregorianCalendar;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.entrystore.repository.util.ThreadAssertions.awaitFinishedWithoutDeadlock;
import static org.entrystore.repository.util.ThreadAssertions.awaitOrThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyBoolean;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class SolrSearchIndexTest {

	private static final URI CONTEXT_1 = URI.create("http://localhost:8181/_contexts/entry/1");
	private static final URI CONTEXT_2 = URI.create("http://localhost:8181/_contexts/entry/2");
	private static final URI ENTRY_1_1 = URI.create("http://localhost:8181/1/entry/1");
	private static final URI ENTRY_1_2 = URI.create("http://localhost:8181/1/entry/2");
	private static final URI ENTRY_1_3 = URI.create("http://localhost:8181/1/entry/3");
	private static final URI ENTRY_1_4 = URI.create("http://localhost:8181/1/entry/4");
	private static final URI ENTRY_2_1 = URI.create("http://localhost:8181/2/entry/1");
	private static final URI METADATA_2_1 = URI.create("http://localhost:8181/2/metadata/1");
	private static final URI PRINCIPAL_ENTRY = URI.create("http://localhost:8181/_principals/entry/5");

	/** How often a waiting purge checks the queue in these tests, instead of every 5 seconds. */
	private static final long PURGE_POLL_MILLIS = 100;

	/** Long enough for a waiting purge to check the queue several times. */
	private static final long NO_PURGE_WINDOW_MILLIS = 10 * PURGE_POLL_MILLIS;

	private RepositoryManager rm;
	private SolrClient solrServer;
	private SolrSearchIndex index;
	private Map<URI, Future> reindexingMap;

	@BeforeEach
	@SuppressWarnings("unchecked")
	public void setUp() throws Exception {
		rm = mock(RepositoryManager.class);
		Config config = new PropertiesConfiguration("EntryStore Test Configuration");
		when(rm.getConfiguration()).thenReturn(config);
		when(rm.getValueFactory()).thenReturn(SimpleValueFactory.getInstance());
		when(rm.getRepositoryURL()).thenReturn(URI.create("http://localhost:8181/").toURL());
		solrServer = mock(SolrClient.class);

		index = new SolrSearchIndex(rm, solrServer);
		index.markRepositoryInitialized();
		index.purgePollMillis = PURGE_POLL_MILLIS;

		Field f = SolrSearchIndex.class.getDeclaredField("reindexing");
		f.setAccessible(true);
		reindexingMap = (Map<URI, Future>) f.get(index);
	}

	@AfterEach
	public void tearDown() {
		if (index != null) {
			index.shutdown();
		}
	}

	@Test
	public void isIndexingReturnsTrueWhenAnyContextIsBeingIndexed() {
		URI ctx = URI.create("http://localhost:8181/_contexts/entry/1");
		reindexingMap.put(ctx, CompletableFuture.completedFuture(null));

		assertTrue(index.isIndexing(), "isIndexing() must be true while any per-context reindex is in progress");
	}

	@Test
	public void reindexDueKeepsAContextQueuedLessThanTenSecondsAfterItsSubmission() throws Exception {
		SolrSearchIndex recording = indexRecordingDelayedReindexes();
		recording.submitContextForDelayedReindex(CONTEXT_1);
		long submitted = delayedReindex().get(CONTEXT_1);

		recording.reindexDue(submitted + TimeUnit.SECONDS.toNanos(10) - 1);

		verify(recording, never()).reindex(any(URI.class));
		assertTrue(delayedReindex().containsKey(CONTEXT_1));
	}

	@Test
	public void reindexDueReindexesAndDequeuesAContextTenSecondsAfterItsSubmission() throws Exception {
		SolrSearchIndex recording = indexRecordingDelayedReindexes();
		recording.submitContextForDelayedReindex(CONTEXT_1);
		long submitted = delayedReindex().get(CONTEXT_1);

		recording.reindexDue(submitted + TimeUnit.SECONDS.toNanos(10));

		verify(recording).reindex(CONTEXT_1);
		assertFalse(delayedReindex().containsKey(CONTEXT_1));
	}

	@Test
	public void reindexDueRestartsTheWaitOfAResubmittedContext() throws Exception {
		SolrSearchIndex recording = indexRecordingDelayedReindexes();
		long firstSubmission = System.nanoTime() - TimeUnit.SECONDS.toNanos(10);
		delayedReindex().put(CONTEXT_1, firstSubmission);

		// e.g. guest granted on the context's resource, then on its metadata: the second must not cancel the first
		recording.submitContextForDelayedReindex(CONTEXT_1);
		recording.reindexDue(firstSubmission + TimeUnit.SECONDS.toNanos(10));

		verify(recording, never()).reindex(any(URI.class));
		assertTrue(delayedReindex().containsKey(CONTEXT_1), "a resubmission must not drop the queued reindex");
	}

	@Test
	public void reindexDueReindexesTheOtherDueContextsWhenOneReindexFails() throws Exception {
		SolrSearchIndex recording = indexRecordingDelayedReindexes();
		// what reindex throws once shutdown() has shut the reindex executor down during a pass
		doThrow(new RejectedExecutionException("simulated")).when(recording).reindex(CONTEXT_1);
		recording.submitContextForDelayedReindex(CONTEXT_1);
		recording.submitContextForDelayedReindex(CONTEXT_2);

		recording.reindexDue(System.nanoTime() + TimeUnit.SECONDS.toNanos(10));

		verify(recording).reindex(CONTEXT_1);
		verify(recording).reindex(CONTEXT_2);
		assertTrue(delayedReindex().isEmpty(), "a failed context is dropped, not retried every second");
	}

	@Test
	public void delayedContextIndexerKeepsRunningAfterAFailedReindex() throws Exception {
		Field executorField = SolrSearchIndex.class.getDeclaredField("reindexExecutor");
		executorField.setAccessible(true);
		// makes every reindex fail with RejectedExecutionException, as during shutdown()
		((ExecutorService) executorField.get(index)).shutdown();

		delayedReindex().put(CONTEXT_1, System.nanoTime() - TimeUnit.SECONDS.toNanos(10));
		await().atMost(10, TimeUnit.SECONDS).until(() -> delayedReindex().isEmpty());
		delayedReindex().put(CONTEXT_2, System.nanoTime() - TimeUnit.SECONDS.toNanos(10));

		await().atMost(10, TimeUnit.SECONDS).until(() -> delayedReindex().isEmpty());
		assertTrue(delayedContextIndexer().isAlive(), "a failed reindex must not end the indexer thread");
	}

	@Test
	public void isIndexingReturnsFalseWhenNoContextIsBeingIndexed() {
		assertFalse(index.isIndexing(), "isIndexing() must be false when reindexing map is empty");
	}

	@Test
	public void isIndexingWithUriReturnsTrueOnlyForMatchingContext() {
		URI ctx1 = URI.create("http://localhost:8181/_contexts/entry/1");
		URI ctx2 = URI.create("http://localhost:8181/_contexts/entry/2");
		reindexingMap.put(ctx1, CompletableFuture.completedFuture(null));

		assertTrue(index.isIndexing(ctx1));
		assertFalse(index.isIndexing(ctx2));
	}

	@Test
	public void isIndexingWithNullReturnsFalseWhenOnlyPerContextEntriesPresent() {
		// Regression-protect: the no-arg method must NOT silently probe the `null` key,
		// and the URI overload must keep its literal containsKey() semantics.
		URI ctx = URI.create("http://localhost:8181/_contexts/entry/1");
		reindexingMap.put(ctx, CompletableFuture.completedFuture(null));

		assertFalse(index.isIndexing(null));
	}

	@Test
	public void reindexSyncContinuesWithRemainingContextsWhenOneContextFails() {
		ContextManager cm = contextManagerListing(CONTEXT_1, CONTEXT_2);
		when(cm.getByEntryURI(CONTEXT_1)).thenThrow(new RepositoryException("Unable to load entry " + CONTEXT_1));
		resolvableContext(cm, "2", deletedEntry(cm, ENTRY_2_1));

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(1, 0, false), result);
		verify(cm).getByEntryURI(CONTEXT_2);
	}

	@Test
	public void reindexSyncRetriesContextThatFailedOnceAfterTheRemainingContexts() {
		ContextManager cm = contextManagerListing(CONTEXT_1, CONTEXT_2);
		when(cm.getByEntryURI(CONTEXT_1))
				.thenThrow(new RepositoryException("Transient failure"))
				.thenReturn(null);
		resolvableContext(cm, "1", deletedEntry(cm, ENTRY_1_1));
		resolvableContext(cm, "2", deletedEntry(cm, ENTRY_2_1));

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(0, 0, false), result);
		InOrder order = inOrder(cm);
		order.verify(cm).getByEntryURI(CONTEXT_1);
		order.verify(cm).getByEntryURI(CONTEXT_2);
		order.verify(cm).getByEntryURI(CONTEXT_1);
	}

	@Test
	public void reindexSyncCountsContextThatFailsAgainOnRetryAsFailed() {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		when(cm.getByEntryURI(CONTEXT_1)).thenThrow(new RepositoryException("Permanent failure"));

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(1, 0, false), result);
		verify(cm, times(2)).getByEntryURI(CONTEXT_1);
	}

	@Test
	public void reindexSyncContinuesWithRemainingContextsWhenOneContextOverflowsTheStack() {
		ContextManager cm = contextManagerListing(CONTEXT_1, CONTEXT_2);
		when(cm.getByEntryURI(CONTEXT_1)).thenThrow(new StackOverflowError());
		resolvableContext(cm, "2", deletedEntry(cm, ENTRY_2_1));

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(1, 0, false), result);
		verify(cm).getByEntryURI(CONTEXT_2);
	}

	@Test
	public void reindexSyncContinuesWithRemainingEntriesWhenLoadingOneEntryOverflowsTheStack() {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1, deletedEntry(cm, ENTRY_1_2));
		when(cm.getEntry(ENTRY_1_1)).thenThrow(new StackOverflowError());

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(0, 1, false), result);
		verify(cm).getEntry(ENTRY_1_2);
	}

	@Test
	public void reindexSyncCountsEntriesThatCannotBeLoaded() {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1, deletedEntry(cm, ENTRY_1_2));
		// cm.getEntry(ENTRY_1_1) is not stubbed and returns null, as for an entry whose graph is missing

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(0, 1, false), result);
	}

	@Test
	public void reindexSyncCountsContextsThatCannotBeResolvedAsFailed() {
		ContextManager cm = contextManagerListing(CONTEXT_1, CONTEXT_2);
		// cm.getContext(...) is not stubbed and returns null for both contexts

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(2, 0, false), result);
	}

	@Test
	public void reindexSyncReportsNoFailuresWhenAllContextsAreIndexed() {
		ContextManager cm = contextManagerListing(CONTEXT_1, CONTEXT_2);
		resolvableContext(cm, "1", deletedEntry(cm, ENTRY_1_1));
		resolvableContext(cm, "2", deletedEntry(cm, ENTRY_2_1));

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(0, 0, false), result);
		assertFalse(result.hasFailures());
	}

	@Test
	public void reindexSyncStopsAndReportsInterruptionWhenThreadIsInterrupted() {
		ContextManager cm = contextManagerListing(CONTEXT_1, CONTEXT_2);
		resolvableContext(cm, "1", deletedEntry(cm, ENTRY_1_1));

		ReindexResult result;
		boolean interruptStatusKept;
		try {
			Thread.currentThread().interrupt();
			result = index.reindexSync();
		} finally {
			interruptStatusKept = Thread.interrupted();
		}

		assertTrue(result.interrupted());
		assertTrue(interruptStatusKept,
				"The caller must still see the interrupt, e.g. to stop waiting for the queue to drain");
		verify(cm, never()).getByEntryURI(CONTEXT_1);
		verify(cm, never()).getByEntryURI(CONTEXT_2);
	}

	@Test
	public void reindexSyncOfContextKeepsTheInterruptFlag() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1);

		boolean interruptStatusKept;
		try {
			Thread.currentThread().interrupt();
			index.reindexSync(CONTEXT_1);
		} finally {
			interruptStatusKept = Thread.interrupted();
		}

		assertTrue(interruptStatusKept, "The caller, e.g. a cancelled reindex task, must still see the interrupt");
		verify(cm, never()).getEntry(any());
	}

	@Test
	public void reindexSyncStopsWithoutRetryWhenContextLoadFailsDuringInterruption() {
		ContextManager cm = contextManagerListing(CONTEXT_1, CONTEXT_2);
		when(cm.getByEntryURI(CONTEXT_1)).thenAnswer(invocation -> {
			Thread.currentThread().interrupt();
			throw new RepositoryException("Interrupted context load");
		});

		try {
			assertEquals(new ReindexResult(1, 0, true), index.reindexSync());
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}
		verify(cm, times(1)).getByEntryURI(CONTEXT_1);
		verify(cm, never()).getByEntryURI(CONTEXT_2);
	}

	@Test
	public void reindexSyncReportsInterruptionWhileLoadingTheLastEmptyContext() {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		Context emptyContext = mock(Context.class);
		when(cm.getContext("1")).thenAnswer(invocation -> {
			Thread.currentThread().interrupt();
			return emptyContext;
		});

		try {
			assertEquals(new ReindexResult(0, 0, true), index.reindexSync());
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	public void reindexSyncReportsInterruptionWhileListingNoContexts() {
		ContextManager cm = contextManagerListing();
		when(cm.getEntries()).thenAnswer(invocation -> {
			Thread.currentThread().interrupt();
			return new LinkedHashSet<URI>();
		});

		try {
			assertEquals(new ReindexResult(0, 0, true), index.reindexSync());
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	public void reindexOfContextPurgesExpiredDocumentsWhenAllEntriesWereProcessed() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", deletedEntry(cm, ENTRY_1_1));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		index.reindexSync(CONTEXT_1);
		index.shutdown(); // waits for the delayed purge

		ArgumentCaptor<UpdateRequest> captor = ArgumentCaptor.forClass(UpdateRequest.class);
		verify(solrServer).request(captor.capture(), any());
		String deleteQuery = captor.getValue().getDeleteQuery().getFirst();
		assertTrue(deleteQuery.startsWith("indexedAt:[* TO "), deleteQuery);
		assertTrue(deleteQuery.endsWith(" AND context:http\\:\\/\\/localhost\\:8181\\/1"), deleteQuery);
	}

	@Test
	public void reindexOfContextRemovesDocumentsOfCorruptEntriesRightAway() throws Exception {
		stopDocumentSubmitter(); // keeps removed documents in the delete queue
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1, ENTRY_1_2, ENTRY_1_3);
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(ENTRY_1_1));
		when(cm.getEntry(ENTRY_1_2)).thenThrow(new StackOverflowError());
		// cm.getEntry(ENTRY_1_3) is not stubbed and returns null, as for an entry that is still being created;
		// its document is left to the purge, which cannot remove the document that its creation posts

		index.reindexSync(CONTEXT_1);

		assertEquals(List.of(ENTRY_1_1, ENTRY_1_2), List.copyOf(deleteQueue()));
	}

	@Test
	public void reindexOfRepairedEntryCancelsThePendingRemovalOfItsDocument() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1);
		Entry repairedEntry = mock(Entry.class);
		when(repairedEntry.getContext()).thenReturn(mock(Context.class));
		when(cm.getEntry(ENTRY_1_1))
				.thenThrow(corruptEntryFailure(ENTRY_1_1), corruptEntryFailure(ENTRY_1_1))
				.thenReturn(repairedEntry);

		indexWithoutDocuments.reindexSync(CONTEXT_1);
		indexWithoutDocuments.reindexSync(CONTEXT_1);
		assertEquals(List.of(ENTRY_1_1), List.copyOf(deleteQueue()));
		indexWithoutDocuments.reindexSync(CONTEXT_1);

		assertTrue(deleteQueue().isEmpty(),
				"A pending deletion must not remove the newer document, even if it is sent after the document");
		assertEquals(1, index.getPostQueueSize());
	}

	@Test
	public void reindexOfCorruptEntryKeepsItsQueuedDocument() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1);
		Entry loadableEntry = mock(Entry.class);
		when(loadableEntry.getContext()).thenReturn(mock(Context.class));
		// The entry loads for one reindex while another one, which read it earlier, finds it corrupt
		when(cm.getEntry(ENTRY_1_1)).thenReturn(loadableEntry).thenThrow(corruptEntryFailure(ENTRY_1_1));

		indexWithoutDocuments.reindexSync(CONTEXT_1);
		indexWithoutDocuments.reindexSync(CONTEXT_1);

		assertTrue(deleteQueue().isEmpty(), "A queued document must not be dropped because of an earlier failure");
		assertEquals(1, index.getPostQueueSize());
	}

	@Test
	public void reindexOfCorruptEntryKeepsItsDocumentBeingSent() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1);
		// The reindex read the entry before its repair, whose document is being sent
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(ENTRY_1_1));
		postQueue().put(ENTRY_1_1, new SolrInputDocument());
		Method drainPostQueue = SolrSearchIndex.SolrInputDocumentSubmitter.class.getDeclaredMethod("drainPostQueue");
		drainPostQueue.setAccessible(true);
		drainPostQueue.invoke(documentSubmitter());

		index.reindexSync(CONTEXT_1);

		assertTrue(deleteQueue().isEmpty(), "A document being sent must not be removed because of an earlier failure");
	}

	@Test
	public void reindexDoesNotRestoreTheDocumentOfAnEntryDeletedConcurrently() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1);
		AtomicBoolean deleted = new AtomicBoolean();
		Entry entry = mock(Entry.class);
		when(entry.getEntryURI()).thenReturn(ENTRY_1_1);
		when(entry.isDeleted()).thenAnswer(invocation -> deleted.get());
		AtomicReference<Thread> deletion = new AtomicReference<>();
		// Another thread deletes the entry after the reindex has checked the entry itself while holding the monitor
		// of the submission queue, and waits for that monitor
		Cache<URI, SolrInputDocument> postQueue = postQueue();
		when(entry.getContext()).thenAnswer(invocation -> {
			if (Thread.holdsLock(postQueue) && deletion.get() == null) {
				deletion.set(Thread.ofPlatform().start(() -> {
					deleted.set(true);
					index.removeEntry(entry);
				}));
				awaitFinishedOrBlocked(deletion.get());
			}
			return mock(Context.class);
		});
		when(cm.getEntry(ENTRY_1_1)).thenReturn(entry);

		indexWithoutDocuments.reindexSync(CONTEXT_1);
		deletion.get().join(TimeUnit.SECONDS.toMillis(10));

		assertEquals(List.of(ENTRY_1_1), List.copyOf(deleteQueue()),
				"The deletion must be queued after the document, or the document must not be queued");
		assertEquals(0, index.getPostQueueSize());
	}

	/**
	 * Waits until the thread has finished or is blocked on a monitor.
	 */
	private static void awaitFinishedOrBlocked(Thread thread) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Thread neither finished nor blocked");
			}
			Thread.yield();
		}
	}

	/**
	 * Returns a spy of the index whose document builds signal that they have started and then wait for the release.
	 */
	private SolrSearchIndex spyBlockingBuildsUntil(CountDownLatch building, CountDownLatch release) {
		SolrSearchIndex spyIndex = spy(index);
		doAnswer(invocation -> {
			building.countDown();
			awaitOrThrow(release);
			return new SolrInputDocument();
		}).when(spyIndex).constructSolrInputDocument(any(), anyBoolean());
		return spyIndex;
	}

	@Test
	public void reindexBuildingADocumentDoesNotDeadlockWithAWriterHoldingTheRepositoryMonitor() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		Object repository = new Object(); // stands in for the monitor of the store
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1));
		Entry writtenEntry = postableEntry(ENTRY_1_2);
		CountDownLatch reindexBuilding = new CountDownLatch(1);
		CountDownLatch writerHoldsRepository = new CountDownLatch(1);
		SolrSearchIndex spyIndex = spy(index);
		doAnswer(invocation -> {
			if (invocation.getArgument(0) != writtenEntry) {
				// The reindex's build loads a cold index, which takes the monitor of the store
				reindexBuilding.countDown();
				awaitOrThrow(writerHoldsRepository);
				synchronized (repository) {
					return new SolrInputDocument();
				}
			}
			return new SolrInputDocument();
		}).when(spyIndex).constructSolrInputDocument(any(), anyBoolean());

		Thread reindex = Thread.ofPlatform().daemon().start(() -> spyIndex.reindexSync(CONTEXT_1));
		awaitOrThrow(reindexBuilding);
		// As an entry write, which posts the entry while holding the monitor of the store
		Thread writer = Thread.ofPlatform().daemon().start(() -> {
			synchronized (repository) {
				writerHoldsRepository.countDown();
				spyIndex.postEntry(writtenEntry);
			}
		});

		awaitFinishedWithoutDeadlock(reindex, writer);
		assertEquals(Set.of(ENTRY_1_1, ENTRY_1_2), postQueue().asMap().keySet());
	}

	@Test
	public void postEntryQueuesTheEntryWithoutBuildingItsDocument() throws Exception {
		stopDocumentSubmitter(); // keeps posted entries in the submission queue
		contextManagerListing();
		SolrSearchIndex spyIndex = spy(index);

		spyIndex.postEntry(postableEntry(ENTRY_1_1));

		// The caller may hold the monitor of the store, which a build must not be done under
		verify(spyIndex, never()).constructSolrInputDocument(any(), anyBoolean());
		assertEquals(Set.of(ENTRY_1_1), postQueue().asMap().keySet());
	}

	@Test
	public void submitterBuildsThePostedEntrysDocumentWithoutHoldingTheSubmissionQueueMonitors() throws Exception {
		ContextManager cm = contextManagerListing();
		Entry entry = postableEntry(ENTRY_1_1);
		when(cm.getEntry(ENTRY_1_1)).thenReturn(entry);
		SolrInputDocument document = new SolrInputDocument();
		AtomicBoolean heldAQueueMonitor = new AtomicBoolean();
		indexWithStoppedSubmitterBuilding(built -> {
			try {
				heldAQueueMonitor.set(Thread.holdsLock(postQueue()) || Thread.holdsLock(deleteQueue()));
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
			return document;
		});
		index.postEntry(entry);

		Map<URI, SolrInputDocument> batch = drainAndBuild();

		assertFalse(heldAQueueMonitor.get(),
				"Building may take the monitor of the store, which entry writes hold while waiting for the queues");
		assertSame(document, batch.get(ENTRY_1_1));
		assertEquals(Set.of(ENTRY_1_1), inFlightAdds());
	}

	@Test
	public void entryPostedWhileTheSubmitterBuildsItsDocumentIsBuiltAgain() throws Exception {
		ContextManager cm = contextManagerListing();
		Entry entry = postableEntry(ENTRY_1_1);
		when(cm.getEntry(ENTRY_1_1)).thenReturn(entry);
		SolrInputDocument newerDocument = new SolrInputDocument();
		AtomicInteger builds = new AtomicInteger();
		indexWithStoppedSubmitterBuilding(built -> {
			if (builds.incrementAndGet() == 1) {
				// The entry is changed while its document is built, and the change posts it again
				index.postEntry(entry);
				return new SolrInputDocument();
			}
			return newerDocument;
		});
		index.postEntry(entry);

		Map<URI, SolrInputDocument> olderBatch = drainAndBuild();

		assertTrue(olderBatch.isEmpty(), "A document built before the change must not be sent");
		assertTrue(inFlightAdds().isEmpty());
		assertEquals(Set.of(ENTRY_1_1), postQueue().asMap().keySet());
		assertSame(newerDocument, drainAndBuild().get(ENTRY_1_1));
	}

	@Test
	public void entryDeletedWhileTheSubmitterBuildsItsDocumentStaysDeleted() throws Exception {
		ContextManager cm = contextManagerListing();
		// Not marked as deleted, as another instance of the deleted entry
		Entry entry = postableEntry(ENTRY_1_1);
		when(cm.getEntry(ENTRY_1_1)).thenReturn(entry);
		indexWithStoppedSubmitterBuilding(built -> {
			index.removeEntry(entry);
			return new SolrInputDocument();
		});
		index.postEntry(entry);

		Map<URI, SolrInputDocument> batch = drainAndBuild();

		assertTrue(batch.isEmpty(), "A document built before the deletion must not be sent after it");
		assertEquals(List.of(ENTRY_1_1), List.copyOf(deleteQueue()));
		assertTrue(postQueue().asMap().isEmpty());
		assertTrue(inFlightAdds().isEmpty());
	}

	@Test
	public void entryWhoseBuildKeepsFailingIsRetriedThenDroppedAndCounted() throws Exception {
		ContextManager cm = contextManagerListing();
		when(cm.getEntry(ENTRY_1_1)).thenThrow(new IllegalStateException("simulated contention"));

		index.postEntry(postableEntry(ENTRY_1_1));

		verify(cm, timeout(10_000).times(3)).getEntry(ENTRY_1_1);
		assertTrue(index.waitForQueueDrain());
		assertEquals(1, index.getDroppedEntryCount());
		verify(solrServer, never()).request(any(), any());
	}

	@Test
	public void submitterBuildsNothingBeforeTheRepositoryIsInitialized() throws Exception {
		ContextManager cm = contextManagerListing();
		index.shutdown();
		index = new SolrSearchIndex(rm, solrServer);

		index.postEntry(postableEntry(ENTRY_1_1));

		verify(cm, after(500).never()).getEntry(ENTRY_1_1);
		index.markRepositoryInitialized();
		verify(cm, timeout(10_000).atLeastOnce()).getEntry(ENTRY_1_1);
	}

	@Test
	public void newerBuildOfAnEntryReplacesTheDocumentOfAnOlderBuildQueuedFirst() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		contextManagerListing();
		Entry entry = postableEntry(ENTRY_1_1);
		SolrInputDocument newerDocument = new SolrInputDocument();
		CountDownLatch olderBuilding = new CountDownLatch(1);
		CountDownLatch newerBuilding = new CountDownLatch(1);
		CountDownLatch olderQueued = new CountDownLatch(1);
		AtomicInteger builds = new AtomicInteger();
		SolrSearchIndex spyIndex = spy(index);
		doAnswer(invocation -> {
			if (builds.incrementAndGet() == 1) {
				olderBuilding.countDown();
				awaitOrThrow(newerBuilding);
				return new SolrInputDocument();
			}
			newerBuilding.countDown();
			awaitOrThrow(olderQueued);
			return newerDocument;
		}).when(spyIndex).constructSolrInputDocument(any(), anyBoolean());
		Thread older = Thread.ofPlatform().daemon().start(() -> buildAndQueueDocument(spyIndex, entry));
		awaitOrThrow(olderBuilding);
		// A second build of the entry starts while the older document is built
		Thread newer = Thread.ofPlatform().daemon().start(() -> buildAndQueueDocument(spyIndex, entry));

		awaitFinishedWithoutDeadlock(older);
		assertNotNull(postQueue().getIfPresent(ENTRY_1_1), "The older document is queued while the newer one is built");
		olderQueued.countDown();
		awaitFinishedWithoutDeadlock(newer);

		assertSame(newerDocument, postQueue().getIfPresent(ENTRY_1_1));
	}

	@Test
	public void reindexOfContextAwaitsTheNewerDocumentOfAnEntryUpdatedWhileItWasBuilt() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		ContextManager cm = contextManagerListing(CONTEXT_1);
		Entry entry = postableEntry(ENTRY_1_1);
		when(cm.getEntry(ENTRY_1_1)).thenReturn(entry);
		resolvableContext(cm, "1", ENTRY_1_1);
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");
		SolrInputDocument reindexDocument = new SolrInputDocument();
		CountDownLatch reindexBuilding = new CountDownLatch(1);
		CountDownLatch updatePosted = new CountDownLatch(1);
		SolrSearchIndex spyIndex = spy(index);
		doAnswer(invocation -> {
			reindexBuilding.countDown();
			awaitOrThrow(updatePosted);
			return reindexDocument;
		}).when(spyIndex).constructSolrInputDocument(any(), anyBoolean());
		Thread reindex = Thread.ofPlatform().daemon().start(() -> spyIndex.reindexSync(CONTEXT_1));
		awaitOrThrow(reindexBuilding);

		spyIndex.postEntry(entry);
		updatePosted.countDown();
		awaitFinishedWithoutDeadlock(reindex);

		// The reindex read the entry before the update, so the entry stays queued for a build of its own
		assertNotNull(postQueue().getIfPresent(ENTRY_1_1));
		assertNotSame(reindexDocument, postQueue().getIfPresent(ENTRY_1_1));
		verify(solrServer, after(NO_PURGE_WINDOW_MILLIS).never()).request(any(), any());
		postQueue().invalidate(ENTRY_1_1); // as the document submitter does when it takes the document
		verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
	}

	@Test
	public void entryDeletedWhileItsDocumentIsBeingBuiltStaysDeleted() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		contextManagerListing();
		// Not marked as deleted, as another instance of the deleted entry
		Entry entry = postableEntry(ENTRY_1_1);
		CountDownLatch building = new CountDownLatch(1);
		CountDownLatch deleted = new CountDownLatch(1);
		SolrSearchIndex spyIndex = spyBlockingBuildsUntil(building, deleted);
		Thread write = Thread.ofPlatform().daemon().start(() -> buildAndQueueDocument(spyIndex, entry));
		awaitOrThrow(building);

		Thread deletion = Thread.ofPlatform().daemon().start(() -> index.removeEntry(entry));
		awaitFinishedOrBlocked(deletion);
		deleted.countDown();
		awaitFinishedWithoutDeadlock(write, deletion);

		assertEquals(List.of(ENTRY_1_1), List.copyOf(deleteQueue()));
		assertTrue(postQueue().asMap().isEmpty(), "A document built before the deletion must not be queued after it");
	}

	@Test
	public void removalOfACorruptEntrysDocumentDoesNotDropTheDocumentOfItsRepairBeingBuilt() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1);
		// The reindex finds the entry corrupt because it reads the entry before the repair
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(ENTRY_1_1));
		CountDownLatch repairBuilding = new CountDownLatch(1);
		CountDownLatch reindexed = new CountDownLatch(1);
		SolrSearchIndex spyIndex = spyBlockingBuildsUntil(repairBuilding, reindexed);
		Entry repairedEntry = postableEntry(ENTRY_1_1);
		Thread repair = Thread.ofPlatform().daemon().start(() -> buildAndQueueDocument(spyIndex, repairedEntry));
		awaitOrThrow(repairBuilding);

		Thread reindex = Thread.ofPlatform().daemon().start(() -> index.reindexSync(CONTEXT_1));
		awaitFinishedOrBlocked(reindex);
		reindexed.countDown();
		awaitFinishedWithoutDeadlock(repair, reindex);

		assertTrue(deleteQueue().isEmpty(), "The repair's document must win over the removal of the corrupt one");
		assertEquals(Set.of(ENTRY_1_1), postQueue().asMap().keySet());
	}

	@Test
	public void removeContextSupersedesTheDocumentOfAnEntryOfTheContextBeingBuilt() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		contextManagerListing();
		// Its context is not marked as deleted, as another instance of the removed context
		Entry entry = postableEntry(ENTRY_1_1);
		URI entryOfContext10 = URI.create("http://localhost:8181/10/entry/1"); // its URI starts with that of context 1
		Entry entryOfAnotherContext = postableEntry(entryOfContext10);
		CountDownLatch building = new CountDownLatch(2);
		CountDownLatch contextRemoved = new CountDownLatch(1);
		SolrSearchIndex spyIndex = spyBlockingBuildsUntil(building, contextRemoved);
		Thread write = Thread.ofPlatform().daemon().start(() -> buildAndQueueDocument(spyIndex, entry));
		Thread otherWrite = Thread.ofPlatform().daemon()
				.start(() -> buildAndQueueDocument(spyIndex, entryOfAnotherContext));
		awaitOrThrow(building);

		Thread removal = Thread.ofPlatform().daemon()
				.start(() -> index.removeContext(URI.create("http://localhost:8181/1")));
		awaitFinishedOrBlocked(removal);
		contextRemoved.countDown();
		awaitFinishedWithoutDeadlock(write, otherWrite, removal);

		assertEquals(Set.of(entryOfContext10), postQueue().asMap().keySet(),
				"Only the documents of the removed context's entries must not be sent after its purge");
	}

	@Test
	public void failedBuildDoesNotKeepWaitForQueueDrainWaiting() throws Exception {
		contextManagerListing();
		Entry entry = postableEntry(ENTRY_1_1);
		SolrSearchIndex spyIndex = spy(index);
		doThrow(new StackOverflowError()).when(spyIndex).constructSolrInputDocument(any(), anyBoolean());

		assertThrows(StackOverflowError.class, () -> buildAndQueueDocument(spyIndex, entry));

		assertTrue(CompletableFuture.supplyAsync(index::waitForQueueDrain).get(5, TimeUnit.SECONDS));
	}

	@Test
	public void waitForQueueDrainWaitsForADocumentBeingBuilt() throws Exception {
		contextManagerListing();
		Entry entry = postableEntry(ENTRY_1_1);
		CountDownLatch building = new CountDownLatch(1);
		CountDownLatch built = new CountDownLatch(1);
		SolrSearchIndex spyIndex = spyBlockingBuildsUntil(building, built);
		Thread write = Thread.ofPlatform().daemon().start(() -> buildAndQueueDocument(spyIndex, entry));
		awaitOrThrow(building);

		AtomicBoolean drained = new AtomicBoolean();
		Thread waiter = Thread.ofPlatform().daemon().name("drain-waiter")
				.start(() -> drained.set(index.waitForQueueDrain()));
		waiter.join(1000);
		assertTrue(waiter.isAlive(), "Both queues are empty but a document is being built");
		built.countDown();
		awaitFinishedWithoutDeadlock(write, waiter);

		assertTrue(drained.get());
	}

	@Test
	public void requeuedFailedDeletionsAreDrainedAfterTheDeletionsQueuedBeforeThem() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions in their queue
		List<URI> queued = new ArrayList<>();
		for (int i = 1; i <= 150; i++) {
			queued.add(URI.create("http://localhost:8181/1/entry/" + i));
		}
		deleteQueue().addAll(queued);
		Method drainDeleteQueue = SolrSearchIndex.SolrInputDocumentSubmitter.class
				.getDeclaredMethod("drainDeleteQueue");
		drainDeleteQueue.setAccessible(true);
		Method requeueDeletes = SolrSearchIndex.SolrInputDocumentSubmitter.class
				.getDeclaredMethod("requeueDeletes", List.class);
		requeueDeletes.setAccessible(true);

		List<?> failedBatch = (List<?>) drainDeleteQueue.invoke(documentSubmitter());
		requeueDeletes.invoke(documentSubmitter(), failedBatch);
		List<?> nextBatch = (List<?>) drainDeleteQueue.invoke(documentSubmitter());

		assertEquals(queued.subList(0, 100), failedBatch);
		// A failed batch must not overtake the deletions that have not been sent yet
		assertEquals(queued.subList(100, 150), nextBatch.subList(0, 50));
		assertEquals(queued.subList(0, 50), nextBatch.subList(50, 100));
	}

	@Test
	public void failedDeletionIsNotRequeuedWhenADocumentOfTheEntryWasQueuedMeanwhile() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		postQueue().put(ENTRY_1_1, new SolrInputDocument()); // queued while the deletion batch was being sent
		Method requeueDeletes = SolrSearchIndex.SolrInputDocumentSubmitter.class
				.getDeclaredMethod("requeueDeletes", List.class);
		requeueDeletes.setAccessible(true);

		requeueDeletes.invoke(documentSubmitter(), List.of(ENTRY_1_1, ENTRY_1_2));

		assertEquals(List.of(ENTRY_1_2), List.copyOf(deleteQueue()));
	}

	@Test
	public void failedAddIsNotRequeuedWhenTheEntryWasDeletedMeanwhile() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions and documents in their queues
		postQueue().put(ENTRY_1_1, new SolrInputDocument());
		postQueue().put(ENTRY_1_2, new SolrInputDocument());
		Method drainPostQueue = SolrSearchIndex.SolrInputDocumentSubmitter.class.getDeclaredMethod("drainPostQueue");
		drainPostQueue.setAccessible(true);
		Method requeueAdds = SolrSearchIndex.SolrInputDocumentSubmitter.class
				.getDeclaredMethod("requeueAdds", Map.class);
		requeueAdds.setAccessible(true);
		Entry deletedEntry = mock(Entry.class);
		when(deletedEntry.getEntryURI()).thenReturn(ENTRY_1_1);

		Object batch = drainPostQueue.invoke(documentSubmitter());
		index.removeEntry(deletedEntry); // deleted while the batch was being sent
		requeueAdds.invoke(documentSubmitter(), batch); // the batch failed

		assertEquals(Set.of(ENTRY_1_2), postQueue().asMap().keySet(),
				"The deletion queued meanwhile must not be followed by the stale document");
		assertEquals(List.of(ENTRY_1_1), List.copyOf(deleteQueue()));
		assertTrue(inFlightAdds().isEmpty());
	}

	@Test
	public void failedAddDoesNotReplaceADocumentQueuedMeanwhile() throws Exception {
		stopDocumentSubmitter(); // keeps queued documents in their queue
		postQueue().put(ENTRY_1_1, new SolrInputDocument());
		Method drainPostQueue = SolrSearchIndex.SolrInputDocumentSubmitter.class.getDeclaredMethod("drainPostQueue");
		drainPostQueue.setAccessible(true);
		Method requeueAdds = SolrSearchIndex.SolrInputDocumentSubmitter.class
				.getDeclaredMethod("requeueAdds", Map.class);
		requeueAdds.setAccessible(true);
		SolrInputDocument newerDocument = new SolrInputDocument();

		Object batch = drainPostQueue.invoke(documentSubmitter());
		postQueue().put(ENTRY_1_1, newerDocument); // the entry was updated while the batch was being sent
		requeueAdds.invoke(documentSubmitter(), batch); // the batch failed

		assertSame(newerDocument, postQueue().getIfPresent(ENTRY_1_1));
		assertTrue(inFlightAdds().isEmpty());
	}

	@Test
	public void addBatchIsRequeuedWhenAnErrorEscapesTheSend() throws Exception {
		doAnswer(invocation -> {
			if (isAddRequest(invocation.getArgument(0))) {
				throw new StackOverflowError("simulated");
			}
			return null;
		}).when(solrServer).request(any(), any());
		postQueue().put(ENTRY_1_1, new SolrInputDocument());
		postQueue().put(ENTRY_1_2, new SolrInputDocument());
		wakeDocumentSubmitter();

		verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isAddRequest), any());
		Thread documentSubmitter = documentSubmitter();
		documentSubmitter.join(TimeUnit.SECONDS.toMillis(10));

		assertFalse(documentSubmitter.isAlive(), "the submitter dies on an Error");
		// The documents must be back in the queue rather than left in flight, where nothing could settle them
		assertEquals(Set.of(ENTRY_1_1, ENTRY_1_2), postQueue().asMap().keySet());
		assertTrue(inFlightAdds().isEmpty());
	}

	@Test
	public void reindexOfContextKeepsIndexedDocumentsWhenLoadingAnEntryFailsForAnotherReason() throws Exception {
		stopDocumentSubmitter(); // keeps removed documents in the delete queue
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1, deletedEntry(cm, ENTRY_1_2));
		// A failure of the store, which may be transient, is not a reason to remove the entry's document
		when(cm.getEntry(ENTRY_1_1)).thenThrow(new RepositoryException("Failed to connect to Repository"));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		ReindexResult result = index.reindexSync();
		index.shutdown(); // waits for a delayed purge, if one was scheduled

		assertEquals(new ReindexResult(0, 1, false), result);
		assertTrue(deleteQueue().isEmpty(), "The document of an entry that may still be loadable must be kept");
		verify(solrServer, never()).request(any(), any());
	}

	@Test
	public void reindexOfContextPurgesExpiredDocumentsWhenAnEntryIsCorrupt() throws Exception {
		stopDocumentSubmitter(); // only the purge reaches Solr
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1, deletedEntry(cm, ENTRY_1_2));
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(ENTRY_1_1));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		index.reindexSync(CONTEXT_1);
		index.shutdown(); // waits for the delayed purge

		assertTrue(sentDeleteQuery().startsWith("indexedAt:[* TO "));
	}

	@Test
	public void reindexOfContextPurgesExpiredDocumentsWhenAnEntryCannotBeFound() throws Exception {
		stopDocumentSubmitter(); // only the purge reaches Solr
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", ENTRY_1_1, deletedEntry(cm, ENTRY_1_2));
		// cm.getEntry(ENTRY_1_1) is not stubbed and returns null, as for an entry whose graph is missing
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		index.reindexSync(CONTEXT_1);
		index.shutdown(); // waits for the delayed purge

		assertTrue(deleteQueue().isEmpty(), "The document of an entry that cannot be found is left to the purge");
		assertTrue(sentDeleteQuery().startsWith("indexedAt:[* TO "));
	}

	@Test
	public void reindexOfContextKeepsIndexedDocumentsWhenAnEntryCannotBeIndexed() throws Exception {
		stopDocumentSubmitter();
		SolrSearchIndex indexFailingDocuments = spy(index);
		doThrow(new IllegalStateException("Unable to extract fulltext"))
				.when(indexFailingDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), deletedEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		ReindexResult result = indexFailingDocuments.reindexSync();
		index.shutdown(); // waits for a delayed purge, if one was scheduled

		assertEquals(new ReindexResult(0, 1, false), result);
		assertTrue(deleteQueue().isEmpty(), "The previous document of an entry that loads must be kept");
		verify(solrServer, never()).request(any(), any());
	}

	@Test
	public void reindexOfContextKeepsIndexedDocumentsWhenContextEntryCannotBeLoaded() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", deletedEntry(cm, ENTRY_1_1));
		// cm.getByEntryURI(CONTEXT_1) is not stubbed and returns null, as for a corrupt context entry

		index.reindexSync(CONTEXT_1);
		index.shutdown(); // waits for a delayed purge, if one was scheduled

		verify(solrServer, never()).request(any(), any());
	}

	@Test
	public void reindexOfContextDoesNotPurgeWhenItsUriIndexIsIncomplete() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		Context context = resolvableContext(cm, "1", deletedEntry(cm, ENTRY_1_1));
		// Entries missing from the listing would otherwise lose their documents (ENTRYSTORE-1095)
		when(context.isIndexComplete()).thenReturn(false);
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		index.reindexSync(CONTEXT_1);
		index.shutdown(); // waits for a delayed purge, if one was scheduled

		verify(solrServer, never()).request(any(), any());
	}

	@Test
	public void reindexOfEmptyContextDoesNotPurge() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1");
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		index.reindexSync(CONTEXT_1);
		index.shutdown(); // waits for a delayed purge, if one was scheduled

		verify(solrServer, never()).request(any(), any());
	}

	@Test
	public void reindexOfContextPurgesOnlyAfterEveryQueuedEntryHasLeftTheQueue() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		// The corrupt entry does not prevent the purge, and its document is removed right away; the deleted entry
		// is not posted.
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), ENTRY_1_3, indexableEntry(cm, ENTRY_1_2),
				deletedEntry(cm, ENTRY_1_4));
		when(cm.getEntry(ENTRY_1_3)).thenThrow(corruptEntryFailure(ENTRY_1_3));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		indexWithoutDocuments.reindexSync(CONTEXT_1);

		assertEquals(2, index.getPostQueueSize());
		assertEquals(List.of(ENTRY_1_3), List.copyOf(deleteQueue()));
		// The submitter takes documents in no particular order, so the purge must not follow the entry posted last
		postQueue().invalidate(ENTRY_1_2); // as the document submitter does when it takes the document
		verify(solrServer, after(NO_PURGE_WINDOW_MILLIS).never()).request(any(), any());
		postQueue().invalidate(ENTRY_1_1);
		verify(solrServer, timeout(10_000)).request(any(), any());
	}

	@Test
	public void shutdownEndsAPurgeWaitingForDocumentsThatTheStoppedSubmitterDidNotSend() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		index.purgePollMillis = TimeUnit.MINUTES.toMillis(1);
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");
		indexWithoutDocuments.reindexSync(CONTEXT_1);
		assertEquals(2, index.getPostQueueSize());

		long start = System.nanoTime();
		index.shutdown();

		// Shutdown forces a purge executor down only after 10 seconds
		assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "shutdown waited for the purge");
		verify(solrServer, never()).request(any(), any());
	}

	@Test
	public void shutdownLetsAWaitingPurgeWhoseDocumentsWereSentRemoveTheExpiredDocuments() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		index.purgePollMillis = TimeUnit.MINUTES.toMillis(1);
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");
		indexWithoutDocuments.reindexSync(CONTEXT_1);
		postQueue().invalidateAll(); // as the document submitter does when it takes the documents

		long start = System.nanoTime();
		index.shutdown();

		assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "shutdown waited for the purge");
		verify(solrServer).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
	}

	@Test
	public void reindexWaitsWhileThePostQueueIsFullAndContinuesOnceSolrTakesDocuments() throws Exception {
		SolrSearchIndex indexWithoutDocuments = indexWithoutDocumentsAndMaxReindexQueueSize(2);
		CountDownLatch solrAvailable = new CountDownLatch(1);
		blockSolrRequestsUntil(solrAvailable);
		ContextManager cm = contextManagerListing(CONTEXT_1);
		URI lastEntry = contextWithFiveIndexableEntries(cm);

		Thread reindex = Thread.ofPlatform().start(() -> indexWithoutDocuments.reindexSync(CONTEXT_1));
		try {
			awaitWaitingForPostQueueCapacity(reindex, 2);
			// At most two documents are in flight and two are queued, so the last entry is not loaded
			verify(cm, after(500).never()).getEntry(lastEntry);
		} finally {
			solrAvailable.countDown();
		}

		reindex.join(TimeUnit.SECONDS.toMillis(10));
		assertFalse(reindex.isAlive());
		verify(cm).getEntry(lastEntry);
		assertTrue(index.waitForQueueDrain());
	}

	@Test
	public void reindexWaitingForThePostQueueStopsWhenInterrupted() throws Exception {
		SolrSearchIndex indexWithoutDocuments = indexWithoutDocumentsAndMaxReindexQueueSize(2);
		blockSolrRequestsUntil(new CountDownLatch(1));
		ContextManager cm = contextManagerListing(CONTEXT_1);
		URI lastEntry = contextWithFiveIndexableEntries(cm);
		AtomicReference<ReindexResult> result = new AtomicReference<>();

		Thread reindex = Thread.ofPlatform().start(() -> result.set(indexWithoutDocuments.reindexSync()));
		awaitWaitingForPostQueueCapacity(reindex, 2);
		reindex.interrupt();

		reindex.join(TimeUnit.SECONDS.toMillis(10));
		assertFalse(reindex.isAlive());
		assertEquals(new ReindexResult(0, 0, true), result.get());
		verify(cm, never()).getEntry(lastEntry);
	}

	@Test
	public void reindexWaitingForThePostQueueStopsOnShutdown() throws Exception {
		SolrSearchIndex indexWithoutDocuments = indexWithoutDocumentsAndMaxReindexQueueSize(2);
		blockSolrRequestsUntil(new CountDownLatch(1));
		ContextManager cm = contextManagerListing(CONTEXT_1);
		URI lastEntry = contextWithFiveIndexableEntries(cm);
		AtomicReference<ReindexResult> result = new AtomicReference<>();

		// As the startup reindex, which shutdown does not interrupt
		Thread reindex = Thread.ofPlatform().start(() -> result.set(indexWithoutDocuments.reindexSync()));
		awaitWaitingForPostQueueCapacity(reindex, 2);
		indexWithoutDocuments.shutdown();

		reindex.join(TimeUnit.SECONDS.toMillis(10));
		assertFalse(reindex.isAlive());
		assertEquals(new ReindexResult(0, 0, true), result.get());
		verify(cm, never()).getEntry(lastEntry);
	}

	@Test
	public void reindexAfterShutdownEndsWithoutLoadingTheContext() {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		index.shutdown();

		ReindexResult result = index.reindexSync();

		assertEquals(new ReindexResult(0, 0, true), result);
		verify(cm, never()).getByEntryURI(CONTEXT_1);
	}

	@Test
	public void reindexDoesNotWaitForAFullPostQueueThatTheStoppedSubmitterWouldNeverDrain() throws Exception {
		SolrSearchIndex indexWithoutDocuments = indexWithoutDocumentsAndMaxReindexQueueSize(2);
		stopDocumentSubmitter();
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2),
				indexableEntry(cm, ENTRY_1_3));

		ReindexResult result = indexWithoutDocuments.reindexSync();

		assertEquals(new ReindexResult(0, 0, true), result);
		assertEquals(2, index.getPostQueueSize());
		verify(cm, never()).getEntry(ENTRY_1_3);
	}

	/**
	 * Replaces the index with one whose reindex waits once the post queue holds the given number of documents, and
	 * returns a spy of it that queues empty documents.
	 */
	private SolrSearchIndex indexWithoutDocumentsAndMaxReindexQueueSize(int maxReindexQueueSize) {
		index.shutdown();
		index = new SolrSearchIndex(rm, solrServer, maxReindexQueueSize);
		index.markRepositoryInitialized();
		index.purgePollMillis = PURGE_POLL_MILLIS;
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		return indexWithoutDocuments;
	}

	/**
	 * Waits until the reindex sleeps for capacity in a post queue that holds the given number of documents: the
	 * capacity wait is the reindex's only timed wait.
	 */
	private void awaitWaitingForPostQueueCapacity(Thread reindex, int queuedDocuments) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (reindex.getState() != Thread.State.TIMED_WAITING || index.getPostQueueSize() != queuedDocuments) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Reindex is not waiting for a full post queue");
			}
			Thread.yield();
		}
	}

	/**
	 * Makes every Solr request wait until the latch opens; an interrupt, as on shutdown, fails the request.
	 */
	private void blockSolrRequestsUntil(CountDownLatch solrAvailable) throws Exception {
		when(solrServer.request(any(), any())).thenAnswer(invocation -> {
			try {
				solrAvailable.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while waiting for Solr", e);
			}
			return null;
		});
	}

	/**
	 * Stubs context 1 with five indexable entries.
	 *
	 * @return the URI of the last entry
	 */
	private static URI contextWithFiveIndexableEntries(ContextManager cm) {
		URI[] entryURIs = new URI[5];
		for (int i = 0; i < entryURIs.length; i++) {
			entryURIs[i] = indexableEntry(cm, URI.create("http://localhost:8181/1/entry/" + (i + 1)));
		}
		resolvableContext(cm, "1", entryURIs);
		return entryURIs[entryURIs.length - 1];
	}

	@Test
	public void reindexOfContextDoesNotPurgeWhileAnAddBatchIsInFlightOrRequeued() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");
		Method drainPostQueue = SolrSearchIndex.SolrInputDocumentSubmitter.class.getDeclaredMethod("drainPostQueue");
		drainPostQueue.setAccessible(true);
		Method requeueAdds = SolrSearchIndex.SolrInputDocumentSubmitter.class
				.getDeclaredMethod("requeueAdds", Map.class);
		requeueAdds.setAccessible(true);

		indexWithoutDocuments.reindexSync(CONTEXT_1);
		Object batch = drainPostQueue.invoke(documentSubmitter()); // the batch is being sent

		assertEquals(0, index.getPostQueueSize());
		verify(solrServer, after(NO_PURGE_WINDOW_MILLIS).never()).request(any(), any());
		requeueAdds.invoke(documentSubmitter(), batch); // the batch failed
		assertEquals(2, index.getPostQueueSize());
		verify(solrServer, after(NO_PURGE_WINDOW_MILLIS).never()).request(any(), any());
		postQueue().invalidate(ENTRY_1_1); // as the document submitter does when it takes the documents
		postQueue().invalidate(ENTRY_1_2);
		verify(solrServer, timeout(10_000)).request(any(), any());
	}

	@Test
	public void reindexOfContextPurgesAfterSolrAcceptedTheAddBatch() throws Exception {
		CountDownLatch addStarted = new CountDownLatch(1);
		CountDownLatch solrAnswers = new CountDownLatch(1);
		try {
			doAnswer(invocation -> {
				if (isAddRequest(invocation.getArgument(0))) {
					addStarted.countDown();
					awaitSolrAnswer(solrAnswers);
				}
				return null;
			}).when(solrServer).request(any(), any());
			// Opened once both documents are queued, so that the submitter takes them in one batch
			index.shutdown();
			index = new SolrSearchIndex(rm, solrServer);
			index.purgePollMillis = PURGE_POLL_MILLIS;
			SolrSearchIndex indexWithoutDocuments = spy(index);
			doReturn(new SolrInputDocument()).when(indexWithoutDocuments)
					.constructSolrInputDocument(any(), anyBoolean());
			ContextManager cm = contextManagerListing(CONTEXT_1);
			resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
			stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

			indexWithoutDocuments.reindexSync(CONTEXT_1);
			index.markRepositoryInitialized();

			assertTrue(addStarted.await(10, TimeUnit.SECONDS));
			assertEquals(0, index.getPostQueueSize());
			AtomicBoolean drained = new AtomicBoolean();
			Thread waiter = new Thread(() -> drained.set(index.waitForQueueDrain()), "drain-waiter");
			waiter.start();
			waiter.join(1000);
			assertTrue(waiter.isAlive(), "the queue is empty but the batch is in flight");
			verify(solrServer, after(NO_PURGE_WINDOW_MILLIS).never())
					.request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
			solrAnswers.countDown();
			verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
			waiter.join(TimeUnit.SECONDS.toMillis(10));
			assertFalse(waiter.isAlive());
			assertTrue(drained.get());
		} finally {
			solrAnswers.countDown();
		}
	}

	@Test
	public void reindexOfContextDoesNotPurgeWhenTheAddBatchFails() throws Exception {
		doAnswer(invocation -> {
			if (isAddRequest(invocation.getArgument(0))) {
				throw new RuntimeException("connection reset");
			}
			return null;
		}).when(solrServer).request(any(), any());
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		indexWithoutDocuments.reindexSync(CONTEXT_1);

		verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isAddRequest), any());
		// The failed batch is requeued
		verify(solrServer, after(NO_PURGE_WINDOW_MILLIS).never())
				.request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
		assertEquals(2, index.getPostQueueSize());
	}

	@Test
	public void reindexOfContextPurgesWhenSolrRejectedTheAddBatch() throws Exception {
		doAnswer(invocation -> {
			if (isAddRequest(invocation.getArgument(0))) {
				throw new RemoteSolrException("localhost", 400, "unknown field", null);
			}
			return null;
		}).when(solrServer).request(any(), any());
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		indexWithoutDocuments.reindexSync(CONTEXT_1);

		// Rejected documents are discarded, so the purge does not wait for them
		verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
		assertEquals(2, index.getRejectedDocumentCount());
	}

	@Test
	public void reindexOfContextTreatsAnEntryDeletedWhilePendingAsSent() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");
		Entry deletedEntry = mock(Entry.class);
		when(deletedEntry.getEntryURI()).thenReturn(ENTRY_1_1);

		indexWithoutDocuments.reindexSync(CONTEXT_1);
		index.removeEntry(deletedEntry); // drops the queued document and queues the deletion

		assertEquals(List.of(ENTRY_1_1), List.copyOf(deleteQueue()));
		assertEquals(1, index.getPostQueueSize());
		postQueue().invalidate(ENTRY_1_2); // as the document submitter does when it takes the document
		verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
	}

	@Test
	public void reindexOfContextKeepsWaitingWhileSolrAnswersDocuments() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		index.purgePollMillis = 2000;
		index.purgeStallNanos = TimeUnit.MILLISECONDS.toNanos(500);
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");
		Method settleAdds = SolrSearchIndex.SolrInputDocumentSubmitter.class.getDeclaredMethod("settleAdds", Map.class);
		settleAdds.setAccessible(true);

		indexWithoutDocuments.reindexSync(CONTEXT_1);
		// Solr answers a document of another context after the purge task took its settled count at the start,
		// and before it checks again after 2 seconds
		Thread.sleep(1000);
		settleAdds.invoke(documentSubmitter(), Map.of(ENTRY_2_1, new SolrInputDocument()));
		postQueue().invalidate(ENTRY_1_1);
		Thread.sleep(2000); // past the stall bound that the check after 2 seconds set, and before the next check
		postQueue().invalidate(ENTRY_1_2);

		// The stall bound has long passed, but Solr kept answering documents, so the purge still runs
		verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
	}

	@Test
	public void reindexOfContextGivesUpWhenSolrAnswersNoDocument() throws Exception {
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		index.purgePollMillis = 1000;
		index.purgeStallNanos = TimeUnit.MILLISECONDS.toNanos(500);
		SolrSearchIndex indexWithoutDocuments = spy(index);
		doReturn(new SolrInputDocument()).when(indexWithoutDocuments).constructSolrInputDocument(any(), anyBoolean());
		ContextManager cm = contextManagerListing(CONTEXT_1);
		resolvableContext(cm, "1", indexableEntry(cm, ENTRY_1_1), indexableEntry(cm, ENTRY_1_2));
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		indexWithoutDocuments.reindexSync(CONTEXT_1);
		Thread.sleep(2000); // the purge checks again after a second and finds the stall bound passed
		postQueue().invalidate(ENTRY_1_1);
		postQueue().invalidate(ENTRY_1_2);

		verify(solrServer, after(2000).never()).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
	}

	@Test
	public void reindexOfContextPurgesWhenMoreEntriesThanOneCheckChunkWereQueued() throws Exception {
		int entries = SolrSearchIndex.SENT_CHECK_CHUNK_SIZE + 1;
		// The reindex must not wait for queue capacity, which the stopped submitter would never provide
		SolrSearchIndex indexWithoutDocuments = indexWithoutDocumentsAndMaxReindexQueueSize(entries + 1);
		stopDocumentSubmitter(); // keeps posted documents in the submission queue
		ContextManager cm = contextManagerListing(CONTEXT_1);
		URI[] entryURIs = new URI[entries];
		for (int i = 0; i < entries; i++) {
			entryURIs[i] = indexableEntry(cm, URI.create("http://localhost:8181/1/entry/" + i));
		}
		resolvableContext(cm, "1", entryURIs);
		stubContextEntry(cm, CONTEXT_1, "http://localhost:8181/1");

		indexWithoutDocuments.reindexSync(CONTEXT_1);

		assertEquals(entries, index.getPostQueueSize());
		postQueue().invalidateAll(); // as the document submitter does when it takes the documents
		// The entries beyond the first chunk must be checked too
		verify(solrServer, timeout(10_000)).request(argThat(SolrSearchIndexTest::isDeleteRequest), any());
	}

	private static boolean isAddRequest(SolrRequest<?> request) {
		return request instanceof UpdateRequest update && update.getDocuments() != null
				&& !update.getDocuments().isEmpty();
	}

	private static boolean isDeleteRequest(SolrRequest<?> request) {
		return request instanceof UpdateRequest update && update.getDeleteQuery() != null;
	}

	/**
	 * Blocks a mocked Solr request until the latch is released. An interruption, i.e. the shutdown of the
	 * submitter, is rethrown as the client would, so that the submitter requeues the batch and stops.
	 */
	private static void awaitSolrAnswer(CountDownLatch solrAnswers) {
		try {
			solrAnswers.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException(e);
		}
	}

	@Test
	public void fastAsyncReindexClearsIndexingStateWhenCleanupStartsBeforeSubmitReturns() throws Exception {
		contextManagerListing(CONTEXT_1);
		Field executorField = SolrSearchIndex.class.getDeclaredField("reindexExecutor");
		executorField.setAccessible(true);
		((ExecutorService) executorField.get(index)).shutdown();
		AtomicReference<Thread> worker = new AtomicReference<>();
		ThreadPoolExecutor fastExecutor = new ThreadPoolExecutor(
				1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
			Thread thread = new Thread(task, "fast-reindex-test");
			worker.set(thread);
			return thread;
		}) {
			@Override
			public void execute(Runnable task) {
				super.execute(task);
				// Hold submit() open until cleanup waits on the map monitor held by the submitting thread.
				// This exercises a fast worker without relying on scheduling luck or arbitrary sleeps.
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				var threadMXBean = ManagementFactory.getThreadMXBean();
				while (System.nanoTime() < deadline) {
					ThreadInfo info = threadMXBean.getThreadInfo(worker.get().threadId());
					if (info != null && info.getThreadState() == Thread.State.BLOCKED
							&& info.getLockOwnerId() == Thread.currentThread().threadId()
							&& info.getLockInfo().getIdentityHashCode() == System.identityHashCode(reindexingMap)) {
						return;
					}
					Thread.yield();
				}
				throw new AssertionError("Worker did not reach reindex cleanup");
			}
		};
		executorField.set(index, fastExecutor);

		index.reindex(CONTEXT_1);
		reindexingFutureOrCompleted(CONTEXT_1).get(10, TimeUnit.SECONDS);

		assertFalse(index.isIndexing(CONTEXT_1),
				"A completed reindex must clear its mapping even if cleanup starts before submit returns");
	}

	@Test
	public void asyncReindexClearsIndexingStateWhenContextFails() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		when(cm.getByEntryURI(CONTEXT_1)).thenThrow(new RepositoryException("Unable to load entry " + CONTEXT_1));

		index.reindex(CONTEXT_1);
		reindexingFutureOrCompleted(CONTEXT_1).get(10, TimeUnit.SECONDS);

		verify(cm).getByEntryURI(CONTEXT_1);
		assertFalse(index.isIndexing(CONTEXT_1), "A failed reindex must not leave the context marked as indexing");
	}

	@Test
	public void asyncReindexClearsIndexingStateWhenContextFailsWithError() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		when(cm.getByEntryURI(CONTEXT_1)).thenThrow(new OutOfMemoryError("simulated"));

		index.reindex(CONTEXT_1);
		reindexingFutureOrCompleted(CONTEXT_1).get(10, TimeUnit.SECONDS);

		verify(cm).getByEntryURI(CONTEXT_1);
		assertFalse(index.isIndexing(CONTEXT_1), "An Error must not leave the context marked as indexing");
	}

	@Test
	public void cancelledAsyncReindexKeepsIndexingStateOfItsReplacement() throws Exception {
		ContextManager cm = contextManagerListing(CONTEXT_1);
		CountDownLatch firstStarted = new CountDownLatch(1);
		CountDownLatch replacementStarted = new CountDownLatch(1);
		CountDownLatch releaseReplacement = new CountDownLatch(1);
		when(cm.getByEntryURI(CONTEXT_1))
				.thenAnswer(invocation -> {
					firstStarted.countDown();
					awaitOrThrow(new CountDownLatch(1)); // blocks until cancelled
					return null;
				})
				.thenAnswer(invocation -> {
					replacementStarted.countDown();
					awaitOrThrow(releaseReplacement);
					return null;
				});

		index.reindex(CONTEXT_1);
		assertTrue(firstStarted.await(10, TimeUnit.SECONDS));
		index.reindex(CONTEXT_1); // cancels the first task and queues its replacement
		// The single reindex thread starts the replacement only after the cancelled task has unwound
		assertTrue(replacementStarted.await(10, TimeUnit.SECONDS));

		assertTrue(index.isIndexing(CONTEXT_1),
				"The cancelled task must not remove the mapping of its running replacement");
		releaseReplacement.countDown();
	}

	/**
	 * The indexer removes itself from the map when it finishes, so a missing future means it is already done.
	 */
	private Future<?> reindexingFutureOrCompleted(URI contextURI) {
		Future<?> indexer = reindexingMap.get(contextURI);
		return indexer != null ? indexer : CompletableFuture.completedFuture(null);
	}

	/**
	 * Stubs a context manager listing the given contexts. Unless stubbed further, none of them resolves to a
	 * context, so that reindexing each of them completes without posting documents.
	 */
	private ContextManager contextManagerListing(URI... contextURIs) {
		PrincipalManager pm = mock(PrincipalManager.class);
		User admin = mock(User.class);
		when(admin.getURI()).thenReturn(URI.create("http://localhost:8181/_principals/resource/_admin"));
		when(pm.getAdminUser()).thenReturn(admin);
		when(rm.getPrincipalManager()).thenReturn(pm);

		ContextManager cm = mock(ContextManager.class);
		when(cm.getEntries()).thenReturn(new LinkedHashSet<>(List.of(contextURIs)));
		when(rm.getContextManager()).thenReturn(cm);
		return cm;
	}

	/**
	 * Stubs a context with the given ID that lists the given entries and whose URI index is complete.
	 */
	private static Context resolvableContext(ContextManager cm, String contextId, URI... entryURIs) {
		Context context = mock(Context.class);
		when(context.getEntries()).thenReturn(new LinkedHashSet<>(List.of(entryURIs)));
		when(context.isIndexComplete()).thenReturn(true);
		when(cm.getContext(contextId)).thenReturn(context);
		return context;
	}

	/**
	 * Stubs an entry that loads but is not posted because it is deleted, which keeps Solr documents out of
	 * the tests that only exercise the reindex bookkeeping.
	 */
	private static URI deletedEntry(ContextManager cm, URI entryURI) {
		Entry entry = mock(Entry.class);
		when(entry.isDeleted()).thenReturn(true);
		when(cm.getEntry(entryURI)).thenReturn(entry);
		return entryURI;
	}

	/**
	 * Stubs an entry that loads and is posted to the submission queue.
	 */
	private static URI indexableEntry(ContextManager cm, URI entryURI) {
		Entry entry = mock(Entry.class);
		when(entry.getContext()).thenReturn(mock(Context.class));
		when(cm.getEntry(entryURI)).thenReturn(entry);
		return entryURI;
	}

	/**
	 * Stubs an entry that an entry write posts with {@link SolrSearchIndex#postEntry(Entry)}; its principal manager
	 * is the one {@link #contextManagerListing(URI...)} stubs.
	 */
	private Entry postableEntry(URI entryURI) {
		Entry entry = mock(Entry.class);
		when(entry.getEntryURI()).thenReturn(entryURI);
		when(entry.getRepositoryManager()).thenReturn(rm);
		when(entry.getContext()).thenReturn(mock(Context.class));
		return entry;
	}

	private SolrSearchIndex.SolrInputDocumentSubmitter documentSubmitter() throws Exception {
		Field f = SolrSearchIndex.class.getDeclaredField("documentSubmitter");
		f.setAccessible(true);
		return (SolrSearchIndex.SolrInputDocumentSubmitter) f.get(index);
	}

	/** As a queueing method does; a test that writes to a queue directly has to do it itself. */
	private void wakeDocumentSubmitter() throws Exception {
		LockSupport.unpark(documentSubmitter());
	}

	/**
	 * Replaces the index by one that builds documents with the given function and whose submitter is stopped, so
	 * that the test drains the submission queue itself, see {@link #drainAndBuild()}.
	 */
	private void indexWithStoppedSubmitterBuilding(Function<Entry, SolrInputDocument> build) throws Exception {
		index.shutdown();
		index = new SolrSearchIndex(rm, solrServer) {
			@Override
			public SolrInputDocument constructSolrInputDocument(Entry entry, boolean extractFulltext) {
				return build.apply(entry);
			}
		};
		stopDocumentSubmitter();
	}

	/** Drains the submission queue as the submitter does, which builds the documents of the posted entries. */
	@SuppressWarnings("unchecked")
	private Map<URI, SolrInputDocument> drainAndBuild() throws Exception {
		Method drainPostQueue = SolrSearchIndex.SolrInputDocumentSubmitter.class.getDeclaredMethod("drainPostQueue");
		drainPostQueue.setAccessible(true);
		return (Map<URI, SolrInputDocument>) drainPostQueue.invoke(documentSubmitter());
	}

	/** Builds and queues the document of an entry as a reindex does. */
	private static void buildAndQueueDocument(SolrSearchIndex index, Entry entry) {
		try {
			Method buildAndQueueDocument = SolrSearchIndex.class
					.getDeclaredMethod("buildAndQueueDocument", URI.class, Entry.class);
			buildAndQueueDocument.setAccessible(true);
			buildAndQueueDocument.invoke(index, entry.getEntryURI(), entry);
		} catch (InvocationTargetException e) {
			if (e.getCause() instanceof Error error) {
				throw error;
			}
			throw new IllegalStateException(e.getCause());
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private void stopDocumentSubmitter() throws Exception {
		Thread documentSubmitter = documentSubmitter();
		documentSubmitter.interrupt();
		documentSubmitter.join(TimeUnit.SECONDS.toMillis(10));
		assertFalse(documentSubmitter.isAlive());
	}

	private Thread delayedContextIndexer() throws Exception {
		Field f = SolrSearchIndex.class.getDeclaredField("delayedContextIndexer");
		f.setAccessible(true);
		return (Thread) f.get(index);
	}

	/**
	 * Stops the delayed context indexer, so that only the test runs {@link SolrSearchIndex#reindexDue}, and returns a
	 * spy of the index that records the contexts it would reindex. The spy shares the queue of the index.
	 */
	private SolrSearchIndex indexRecordingDelayedReindexes() throws Exception {
		Thread delayedContextIndexer = delayedContextIndexer();
		delayedContextIndexer.interrupt();
		delayedContextIndexer.join(TimeUnit.SECONDS.toMillis(10));
		assertFalse(delayedContextIndexer.isAlive());
		SolrSearchIndex recording = spy(index);
		doNothing().when(recording).reindex(any(URI.class));
		return recording;
	}

	@SuppressWarnings("unchecked")
	private Cache<URI, SolrInputDocument> postQueue() throws Exception {
		Field f = SolrSearchIndex.class.getDeclaredField("postQueue");
		f.setAccessible(true);
		return (Cache<URI, SolrInputDocument>) f.get(index);
	}

	@SuppressWarnings("unchecked")
	private Set<URI> inFlightAdds() throws Exception {
		Field f = SolrSearchIndex.class.getDeclaredField("inFlightAdds");
		f.setAccessible(true);
		return (Set<URI>) f.get(index);
	}

	@SuppressWarnings("unchecked")
	private Set<URI> deleteQueue() throws Exception {
		Field f = SolrSearchIndex.class.getDeclaredField("deleteQueue");
		f.setAccessible(true);
		return (Set<URI>) f.get(index);
	}

	@SuppressWarnings("unchecked")
	private Map<URI, Long> delayedReindex() throws Exception {
		Field f = SolrSearchIndex.class.getDeclaredField("delayedReindex");
		f.setAccessible(true);
		return (Map<URI, Long>) f.get(index);
	}

	/**
	 * Returns the delete query of the only request sent to Solr.
	 */
	private String sentDeleteQuery() throws Exception {
		ArgumentCaptor<UpdateRequest> captor = ArgumentCaptor.forClass(UpdateRequest.class);
		verify(solrServer).request(captor.capture(), any());
		return captor.getValue().getDeleteQuery().getFirst();
	}

	/**
	 * Returns the exception that loading an entry with corrupt data throws: the context wraps the cause.
	 */
	private static RepositoryException corruptEntryFailure(URI entryURI) {
		return new RepositoryException("Unable to load entry " + entryURI,
				new CorruptEntryException(entryURI, "Entry graph <" + entryURI + "> is corrupt"));
	}

	private static void stubContextEntry(ContextManager cm, URI contextURI, String contextResourceURI) {
		Entry contextEntry = mock(Entry.class);
		when(contextEntry.getResourceURI()).thenReturn(URI.create(contextResourceURI));
		when(cm.getByEntryURI(contextURI)).thenReturn(contextEntry);
	}

	@Disabled("To be implemented")
	@Test
	public void testShutdown() throws Exception {
		// TODO
	}

	@Test
	public void clearSolrIndexBuildsUtcMillisecondDateRangeDeleteQuery() throws Exception {
		SolrClient client = mock(SolrClient.class);
		Date expiration = Date.from(Instant.parse("2024-01-15T10:30:00.123Z"));

		assertTrue(index.clearSolrIndex(client, expiration, null));

		ArgumentCaptor<UpdateRequest> captor = ArgumentCaptor.forClass(UpdateRequest.class);
		verify(client).request(captor.capture(), any());
		assertEquals(
			"indexedAt:[* TO 2024\\-01\\-15T10\\:30\\:00.123Z}",
			captor.getValue().getDeleteQuery().getFirst());
	}

	@Test
	public void removeContextBuildsContextOnlyDeleteQuery() throws Exception {
		assertTrue(index.removeContext(URI.create("http://localhost:8181/1")));

		assertEquals("context:http\\:\\/\\/localhost\\:8181\\/1", sentDeleteQuery());
	}

	@Test
	public void removeContextDropsTheQueuedDocumentsOfTheContextOnly() throws Exception {
		stopDocumentSubmitter(); // keeps queued documents in their queue
		URI entryOfContext10 = URI.create("http://localhost:8181/10/entry/1");
		postQueue().put(ENTRY_1_1, new SolrInputDocument()); // would otherwise be sent after the purge
		postQueue().put(ENTRY_2_1, new SolrInputDocument());
		postQueue().put(entryOfContext10, new SolrInputDocument()); // its URI starts with that of context 1

		index.removeContext(URI.create("http://localhost:8181/1"));

		assertEquals(Set.of(ENTRY_2_1, entryOfContext10), postQueue().asMap().keySet());
	}

	@Test
	public void removeContextKeepsAFailedBatchFromQueuingTheContextsDocumentsAgain() throws Exception {
		stopDocumentSubmitter(); // keeps queued documents in their queue
		postQueue().put(ENTRY_1_1, new SolrInputDocument());
		Method drainPostQueue = SolrSearchIndex.SolrInputDocumentSubmitter.class.getDeclaredMethod("drainPostQueue");
		drainPostQueue.setAccessible(true);
		Method requeueAdds = SolrSearchIndex.SolrInputDocumentSubmitter.class
				.getDeclaredMethod("requeueAdds", Map.class);
		requeueAdds.setAccessible(true);

		Object batch = drainPostQueue.invoke(documentSubmitter());
		index.removeContext(URI.create("http://localhost:8181/1")); // removed while the batch was being sent
		requeueAdds.invoke(documentSubmitter(), batch); // the batch failed

		assertTrue(postQueue().asMap().isEmpty(), "the removed context's document must not be sent after the purge");
		assertTrue(inFlightAdds().isEmpty());
	}

	@Test
	public void removeContextReturnsFalseWhenSolrRequestFails() throws Exception {
		when(solrServer.request(any(), any())).thenThrow(new SolrServerException("solr down"));

		assertFalse(index.removeContext(URI.create("http://localhost:8181/1")));
	}

	@Test
	public void removeContextPropagatesASolrRejection() throws Exception {
		RemoteSolrException rejection = new RemoteSolrException("localhost", 403, "Forbidden", null);
		when(solrServer.request(any(), any())).thenThrow(rejection);

		SolrException thrown = assertThrows(SolrException.class,
				() -> index.removeContext(URI.create("http://localhost:8181/1")));
		assertSame(rejection, thrown);
	}

	@Test
	public void clearSolrIndexCombinesDateAndContextClausesWithAnd() throws Exception {
		SolrClient client = mock(SolrClient.class);
		Date expiration = Date.from(Instant.parse("2024-01-15T10:30:00.123Z"));

		assertTrue(index.clearSolrIndex(client, expiration, URI.create("http://localhost:8181/1")));

		ArgumentCaptor<UpdateRequest> captor = ArgumentCaptor.forClass(UpdateRequest.class);
		verify(client).request(captor.capture(), any());
		assertEquals(
			"indexedAt:[* TO 2024\\-01\\-15T10\\:30\\:00.123Z} AND context:http\\:\\/\\/localhost\\:8181\\/1",
			captor.getValue().getDeleteQuery().getFirst());
	}

	@Test
	public void clearSolrIndexReturnsFalseWhenSolrRequestFails() throws Exception {
		SolrClient client = mock(SolrClient.class);
		when(client.request(any(), any())).thenThrow(new SolrServerException("solr down"));

		assertFalse(index.clearSolrIndex(client, new Date(), null));
	}

	@Test
	public void dateToSolrDateStringNormalizesOffsetAndUndefinedTimezoneToUtc() throws Exception {
		Method dateToSolrDateString = SolrSearchIndex.class.getDeclaredMethod("dateToSolrDateString", XMLGregorianCalendar.class);
		dateToSolrDateString.setAccessible(true);
		DatatypeFactory factory = DatatypeFactory.newInstance();

		// +02:00 offset must be shifted to the same instant in UTC
		XMLGregorianCalendar withOffset = factory.newXMLGregorianCalendar("2024-01-15T12:30:00.123+02:00");
		assertEquals("2024-01-15T10:30:00.123Z", dateToSolrDateString.invoke(index, withOffset));

		// undefined timezone must be interpreted as UTC, not the JVM default zone
		XMLGregorianCalendar undefinedTimezone = factory.newXMLGregorianCalendar("2024-01-15T10:30:00.123");
		assertEquals("2024-01-15T10:30:00.123Z", dateToSolrDateString.invoke(index, undefinedTimezone));
	}

	@Test
	public void addGenericMetadataFieldsIndexesOneLiteralLTermPerLabelAndLanguage() {
		ValueFactory vf = SimpleValueFactory.getInstance();
		IRI predicate = vf.createIRI("http://example.org/ns/place");
		IRI subjectA = vf.createIRI("http://example.org/a");
		IRI subjectB = vf.createIRI("http://example.org/b");
		Model model = new LinkedHashModel();
		model.add(subjectA, predicate, vf.createLiteral("Sverige", "sv"));
		model.add(subjectB, predicate, vf.createLiteral("Sverige", "sv"));
		model.add(subjectA, predicate, vf.createLiteral("Sverige", "nb"));
		model.add(subjectA, predicate, vf.createLiteral("Sweden", "en"));
		model.add(subjectB, predicate, vf.createLiteral("Sverige"));
		String hash = Hashing.hash(predicate.stringValue(), HashType.MD5).substring(0, 8);
		SolrInputDocument doc = new SolrInputDocument();

		index.addGenericMetadataFields(doc, model, false);

		// literal_s keeps collapsing the same label across languages
		assertEquals(Set.of("Sverige", "Sweden"), Set.copyOf(doc.getFieldValues("metadata.predicate.literal_s." + hash)));
		// literal_l keeps one term per (label, language); the repeated "Sverige"@sv is deduplicated
		Collection<Object> langTerms = doc.getFieldValues("metadata.predicate.literal_l." + hash);
		assertEquals(4, langTerms.size());
		Set<LangFacetValue> decoded = langTerms.stream()
				.map(Object::toString)
				.map(LangFacetValue::decode)
				.collect(Collectors.toSet());
		assertEquals(Set.of(
				new LangFacetValue("Sverige", "sv"),
				new LangFacetValue("Sverige", "nb"),
				new LangFacetValue("Sweden", "en"),
				new LangFacetValue("Sverige", null)), decoded);
	}

	@Test
	public void addGenericMetadataFieldsWritesRelatedLiteralLFieldForRelatedGraph() {
		ValueFactory vf = SimpleValueFactory.getInstance();
		IRI predicate = vf.createIRI("http://example.org/ns/place");
		Model model = new LinkedHashModel();
		model.add(vf.createIRI("http://example.org/a"), predicate, vf.createLiteral("Sweden", "en"));
		String hash = Hashing.hash(predicate.stringValue(), HashType.MD5).substring(0, 8);
		SolrInputDocument doc = new SolrInputDocument();

		index.addGenericMetadataFields(doc, model, true);

		assertEquals(new LangFacetValue("Sweden", "en"),
				LangFacetValue.decode(doc.getFieldValue("related.metadata.predicate.literal_l." + hash).toString()));
		assertNull(doc.getFieldValues("metadata.predicate.literal_l." + hash));
	}

	@Test
	public void addGenericMetadataFieldsNormalisesTheCompanionLanguageTag() {
		ValueFactory vf = SimpleValueFactory.getInstance();
		IRI predicate = vf.createIRI("http://example.org/ns/place");
		Model model = new LinkedHashModel();
		model.add(vf.createIRI("http://example.org/a"), predicate, vf.createLiteral("Colour", "en-gb"));
		model.add(vf.createIRI("http://example.org/a"), predicate, vf.createLiteral("F\u00e4rg", "SV"));
		String hash = Hashing.hash(predicate.stringValue(), HashType.MD5).substring(0, 8);
		SolrInputDocument doc = new SolrInputDocument();

		index.addGenericMetadataFields(doc, model, false);

		Set<LangFacetValue> decoded = doc.getFieldValues("metadata.predicate.literal_l." + hash).stream()
				.map(Object::toString)
				.map(LangFacetValue::decode)
				.collect(Collectors.toSet());
		assertEquals(Set.of(new LangFacetValue("Colour", "en-GB"), new LangFacetValue("F\u00e4rg", "sv")), decoded);
	}

	@Test
	public void addGenericMetadataFieldsSkipsTheCompanionForLabelsOverTheCap() {
		ValueFactory vf = SimpleValueFactory.getInstance();
		IRI predicate = vf.createIRI("http://example.org/ns/description");
		String longLabel = "x".repeat(LangFacetValue.MAX_LABEL_LENGTH + 1);
		Model model = new LinkedHashModel();
		model.add(vf.createIRI("http://example.org/a"), predicate, vf.createLiteral(longLabel, "en"));
		model.add(vf.createIRI("http://example.org/a"), predicate, vf.createLiteral("short", "en"));
		String hash = Hashing.hash(predicate.stringValue(), HashType.MD5).substring(0, 8);
		SolrInputDocument doc = new SolrInputDocument();

		index.addGenericMetadataFields(doc, model, false);

		// literal_s still carries the long label; only the language companion is capped
		assertEquals(Set.of(longLabel, "short"), Set.copyOf(doc.getFieldValues("metadata.predicate.literal_s." + hash)));
		Collection<Object> langTerms = doc.getFieldValues("metadata.predicate.literal_l." + hash);
		assertEquals(1, langTerms.size());
		assertEquals(new LangFacetValue("short", "en"), LangFacetValue.decode(langTerms.iterator().next().toString()));
	}

	@Test
	@SuppressWarnings("unchecked")
	public void rejectedDocumentCountGrowsWhenSolrRejectsAnAddBatch() throws Exception {
		// An HTTP 400 (for example an unknown field under an outdated schema) discards the batch; the count is
		// what lets startup tell a rejected reindex from a successful one.
		when(solrServer.request(any(), any()))
				.thenThrow(new RemoteSolrException("localhost", 400, "unknown field metadata.predicate.literal_l.x", null));
		Field f = SolrSearchIndex.class.getDeclaredField("postQueue");
		f.setAccessible(true);
		Cache<URI, SolrInputDocument> postQueue = (Cache<URI, SolrInputDocument>) f.get(index);
		SolrInputDocument doc = new SolrInputDocument();
		doc.addField("uri", "http://example.org/e1");
		assertEquals(0, index.getRejectedDocumentCount());

		postQueue.put(URI.create("http://example.org/e1"), doc);
		wakeDocumentSubmitter();

		assertTrue(index.waitForQueueDrain(), "a discarded batch leaves the queue empty");
		assertEquals(1, index.getRejectedDocumentCount());
	}

	@Disabled("To be implemented")
	@Test
	public void testReindexLiterals() throws Exception {
		// TODO
	}

	@Disabled("To be implemented")
	@Test
	public void testConstructSolrInputDocument() throws Exception {
		// TODO
	}

	@Disabled("To be implemented")
	@Test
	public void testPostEntry() throws Exception {
		// TODO
	}

	@Disabled("To be implemented")
	@Test
	public void testRemoveEntry() throws Exception {
		// TODO
	}

	@Test
	public void sendQuerySkipsHitWhoseEntryIsCorrupt() throws Exception {
		ContextManager cm = contextManagerListing();
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(ENTRY_1_1));
		Entry readableEntry = mock(Entry.class);
		when(readableEntry.getEntryType()).thenReturn(EntryType.Local);
		when(readableEntry.getRepositoryManager()).thenReturn(rm);
		when(cm.getEntry(ENTRY_1_2)).thenReturn(readableEntry);
		solrReturnsHits(ENTRY_1_1, ENTRY_1_2);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertEquals(Set.of(readableEntry), result.getEntries());
		assertEquals(1, result.getHits());
	}

	@Test
	public void sendQuerySkipsHitWhoseEntryOverflowsTheStack() throws Exception {
		ContextManager cm = contextManagerListing();
		when(cm.getEntry(ENTRY_1_1)).thenThrow(new StackOverflowError());
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(0, result.getHits());
	}

	@Test
	public void sendQueryKeepsReferenceHitWhoseReferencedEntryCannotBeResolved() throws Exception {
		ContextManager cm = contextManagerListing();
		URI baseURI = URI.create("http://localhost:8181/");
		Entry reference = mock(Entry.class);
		when(reference.getEntryType()).thenReturn(EntryType.LinkReference);
		when(reference.getRepositoryManager()).thenReturn(rm);
		when(reference.getCachedExternalMetadata()).thenReturn(mock(LocalMetadataWrapper.class));
		when(reference.getExternalMetadataURI()).thenReturn(baseURI);
		when(cm.getEntry(ENTRY_1_1)).thenReturn(reference);
		// As ContextManager.getEntry answers for a URI that does not denote an entry, e.g. the base URL stored
		// before such external metadata URIs were rejected
		when(cm.getEntry(baseURI)).thenReturn(null);
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertEquals(Set.of(reference), result.getEntries());
		assertEquals(1, result.getHits());
	}

	@Test
	public void sendQuerySkipsReferenceHitTheCallerMayNotReadThoughItsTargetIsReadable() throws Exception {
		ContextManager cm = contextManagerListing();
		Entry reference = referenceTo(cm, ENTRY_1_1, METADATA_2_1, ENTRY_2_1);
		when(cm.getEntry(METADATA_2_1)).thenReturn(mock(Entry.class));
		deny(reference);
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(0, result.getHits());
	}

	@Test
	public void sendQuerySkipsReferenceHitTheCallerMayNotReadWhoseTargetIsMissing() throws Exception {
		ContextManager cm = contextManagerListing();
		Entry reference = referenceTo(cm, ENTRY_1_1, METADATA_2_1, ENTRY_2_1);
		when(cm.getEntry(METADATA_2_1)).thenReturn(null);
		deny(reference);
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(0, result.getHits());
	}

	@Test
	public void sendQuerySkipsReadableReferenceHitWhoseTargetTheCallerMayNotRead() throws Exception {
		ContextManager cm = contextManagerListing();
		referenceTo(cm, ENTRY_1_1, METADATA_2_1, ENTRY_2_1);
		Entry target = mock(Entry.class);
		when(cm.getEntry(METADATA_2_1)).thenReturn(target);
		deny(target);
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(0, result.getHits());
	}

	@Test
	public void sendQueryKeepsReferenceHitWhenTheCallerMayReadItAndItsTarget() throws Exception {
		ContextManager cm = contextManagerListing();
		Entry reference = referenceTo(cm, ENTRY_1_1, METADATA_2_1, ENTRY_2_1);
		Entry target = mock(Entry.class);
		when(cm.getEntry(METADATA_2_1)).thenReturn(target);
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertEquals(Set.of(reference), result.getEntries());
		PrincipalManager pm = rm.getPrincipalManager();
		verify(pm).checkAuthenticatedUserAuthorized(reference, AccessProperty.ReadMetadata);
		verify(pm).checkAuthenticatedUserAuthorized(target, AccessProperty.ReadMetadata);
	}

	/** Makes the access check deny the caller ReadMetadata on the given entry. */
	private void deny(Entry entry) {
		// fetched first: a call on another mock between doThrow and when leaves the stubbing unfinished
		PrincipalManager pm = rm.getPrincipalManager();
		doThrow(new AuthorizationException(null, entry, AccessProperty.ReadMetadata)).when(pm)
				.checkAuthenticatedUserAuthorized(entry, AccessProperty.ReadMetadata);
	}

	@Test
	public void sendQueryFailsWhenLoadingAHitFailsForAnotherReason() throws Exception {
		ContextManager cm = contextManagerListing();
		// A failure of the store must not turn into an empty search result
		when(cm.getEntry(ENTRY_1_1)).thenThrow(new RepositoryException("Failed to connect to Repository"));
		solrReturnsHits(ENTRY_1_1);

		assertThrows(RepositoryException.class,
				() -> index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10)));
	}

	@Test
	public void sendQuerySkipsHitWhoseContextEntryIsCorrupt() throws Exception {
		ContextManager cm = contextManagerListing();
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(CONTEXT_1));
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(0, result.getHits());
	}

	@Test
	public void sendQuerySwitchesMacroExpansionOff() throws Exception {
		// with macros on, from${x:I}ndex in a client query would reach Solr as the fromIndex the REST layer refuses
		contextManagerListing();
		solrReturnsHits();

		index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		ArgumentCaptor<SolrParams> sent = ArgumentCaptor.forClass(SolrParams.class);
		verify(solrServer).query(sent.capture(), eq(SolrRequest.METHOD.POST));
		assertEquals("false", sent.getValue().get("expandMacros"));
	}

	@Test
	public void sendQueryDoesNotRemoveTheDocumentOfACorruptHit() throws Exception {
		stopDocumentSubmitter(); // keeps queued deletions in their queue
		ContextManager cm = contextManagerListing();
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(ENTRY_1_1));
		solrReturnsHits(ENTRY_1_1);

		index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(deleteQueue().isEmpty(), "A search must leave the removal of documents to the reindex");
	}

	@Test
	public void sendQueryFailsWhenLoadingAHitFailsBecauseAnotherEntryIsCorrupt() throws Exception {
		ContextManager cm = contextManagerListing();
		// As when the access check on a cached hit loads a corrupt principal
		when(cm.getEntry(ENTRY_1_1)).thenThrow(corruptEntryFailure(PRINCIPAL_ENTRY));
		solrReturnsHits(ENTRY_1_1);

		assertThrows(RepositoryException.class,
				() -> index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10)));
	}

	@Test
	public void sendQueryFailsWhenTheAccessCheckFailsBecauseOfACorruptPrincipal() throws Exception {
		ContextManager cm = contextManagerListing();
		Entry entry = mock(Entry.class);
		when(entry.getEntryType()).thenReturn(EntryType.Local);
		when(entry.getRepositoryManager()).thenReturn(rm);
		when(cm.getEntry(ENTRY_1_1)).thenReturn(entry);
		PrincipalManager pm = rm.getPrincipalManager();
		doThrow(corruptEntryFailure(PRINCIPAL_ENTRY)).when(pm)
				.checkAuthenticatedUserAuthorized(entry, AccessProperty.ReadMetadata);
		solrReturnsHits(ENTRY_1_1);

		assertThrows(RepositoryException.class,
				() -> index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10)));
	}

	@Test
	public void sendQuerySkipsReferenceHitWhoseReferencedEntryIsCorrupt() throws Exception {
		ContextManager cm = contextManagerListing();
		referenceTo(cm, ENTRY_1_1, METADATA_2_1, ENTRY_2_1);
		// The access to the referenced metadata, which the indexed document may contain, cannot be checked
		when(cm.getEntry(METADATA_2_1)).thenThrow(corruptEntryFailure(ENTRY_2_1));
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(0, result.getHits());
	}

	@Test
	public void sendQuerySkipsReferenceHitWhoseReferencedEntrysContextEntryIsCorrupt() throws Exception {
		ContextManager cm = contextManagerListing();
		referenceTo(cm, ENTRY_1_1, METADATA_2_1, ENTRY_2_1);
		when(cm.getEntry(METADATA_2_1)).thenThrow(corruptEntryFailure(CONTEXT_2));
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(0, result.getHits());
	}

	@Test
	public void sendQueryFailsWhenLoadingTheReferencedEntryFailsBecauseAnotherEntryIsCorrupt() throws Exception {
		ContextManager cm = contextManagerListing();
		referenceTo(cm, ENTRY_1_1, METADATA_2_1, ENTRY_2_1);
		// As when the access check on the cached referenced entry loads a corrupt principal
		when(cm.getEntry(METADATA_2_1)).thenThrow(corruptEntryFailure(PRINCIPAL_ENTRY));
		solrReturnsHits(ENTRY_1_1);

		assertThrows(RepositoryException.class,
				() -> index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10)));
	}

	/**
	 * Stubs a LinkReference that the given hit loads as, whose external metadata is the local metadata of the given
	 * referenced entry.
	 */
	private Entry referenceTo(ContextManager cm, URI hitURI, URI externalMetadataURI, URI referencedEntryURI) {
		LocalMetadataWrapper wrapper = mock(LocalMetadataWrapper.class);
		when(wrapper.getReferencedEntryURI()).thenReturn(referencedEntryURI);
		Entry reference = mock(Entry.class);
		when(reference.getEntryType()).thenReturn(EntryType.LinkReference);
		when(reference.getRepositoryManager()).thenReturn(rm);
		when(reference.getCachedExternalMetadata()).thenReturn(wrapper);
		when(reference.getExternalMetadataURI()).thenReturn(externalMetadataURI);
		when(cm.getEntry(hitURI)).thenReturn(reference);
		return reference;
	}

	@Test
	public void failureKindIsTheSameForTheSameFailureOfDifferentEntries() {
		assertEquals(SolrSearchIndex.failureKind("Unable to load entry", corruptEntryFailure(ENTRY_1_1)),
				SolrSearchIndex.failureKind("Unable to load entry", corruptEntryFailure(ENTRY_1_2)));
	}

	@Test
	public void failureKindDiffersForADifferentCause() {
		assertNotEquals(SolrSearchIndex.failureKind("Unable to load entry", corruptEntryFailure(ENTRY_1_1)),
				SolrSearchIndex.failureKind("Unable to load entry", new RepositoryException("Failed to connect")));
	}

	@Test
	public void failureKindDiffersForADifferentMessage() {
		assertNotEquals(SolrSearchIndex.failureKind("Unable to load entry", corruptEntryFailure(ENTRY_1_1)),
				SolrSearchIndex.failureKind("Not indexing entry", corruptEntryFailure(ENTRY_1_1)));
	}

	private void solrReturnsHits(URI... entryURIs) throws Exception {
		SolrDocumentList docs = new SolrDocumentList();
		for (URI entryURI : entryURIs) {
			SolrDocument doc = new SolrDocument();
			doc.setField("uri", entryURI.toString());
			docs.add(doc);
		}
		docs.setNumFound(entryURIs.length);
		QueryResponse response = mock(QueryResponse.class);
		when(response.getResults()).thenReturn(docs);
		when(solrServer.query(any(SolrParams.class), eq(SolrRequest.METHOD.POST))).thenReturn(response);
	}

	private static final URI SEARCHING_USER = URI.create("http://localhost:8181/_principals/resource/7");
	private static final URI GUEST = URI.create("http://localhost:8181/_principals/resource/_guest");
	private static final String READ_FILTER = "{!bool should=$esacl.direct should=$esacl.viaReference}";

	/**
	 * Makes the thread's caller a user with authorization checks on, whose searches the read-access filter restricts
	 * unless it is the admin or an admin-group member.
	 */
	private ContextManager callerSearching(boolean adminOrAdminGroup) {
		ContextManager cm = contextManagerListing();
		PrincipalManager pm = rm.getPrincipalManager();
		when(rm.isCheckForAuthorization()).thenReturn(true);
		when(pm.getAuthenticatedUserURI()).thenReturn(SEARCHING_USER);
		when(pm.isUserAdminOrAdminGroup(SEARCHING_USER)).thenReturn(adminOrAdminGroup);
		when(pm.getAclPrincipalsOfAuthenticatedUser()).thenReturn(Set.of(SEARCHING_USER, GUEST));
		Entry contextsEntry = mock(Entry.class);
		when(contextsEntry.getResourceURI()).thenReturn(URI.create("http://localhost:8181/_contexts"));
		when(cm.getEntry()).thenReturn(contextsEntry);
		return cm;
	}

	/** Stubs a local entry that the given hit loads as and whose metadata the access check denies. */
	private void deniedLocalHit(ContextManager cm, URI hitURI) {
		Entry entry = mock(Entry.class);
		when(entry.getEntryType()).thenReturn(EntryType.Local);
		when(entry.getRepositoryManager()).thenReturn(rm);
		when(cm.getEntry(hitURI)).thenReturn(entry);
		// fetched first: a call on another mock between doThrow and when leaves the stubbing unfinished
		PrincipalManager pm = rm.getPrincipalManager();
		doThrow(new AuthorizationException(null, entry, AccessProperty.ReadMetadata)).when(pm)
				.checkAuthenticatedUserAuthorized(entry, AccessProperty.ReadMetadata);
	}

	private List<SolrParams> sentSearches() throws Exception {
		ArgumentCaptor<SolrParams> sent = ArgumentCaptor.forClass(SolrParams.class);
		verify(solrServer, atLeastOnce()).query(sent.capture(), eq(SolrRequest.METHOD.POST));
		return sent.getAllValues();
	}

	private static long readFiltersIn(SolrParams params) {
		String[] filterQueries = params.getParams("fq");
		return filterQueries == null ? 0 : Stream.of(filterQueries).filter(READ_FILTER::equals).count();
	}

	@Test
	public void sendQueryRestrictsTheSearchOfACallerWhoIsNotAnAdmin() throws Exception {
		callerSearching(false);
		solrReturnsHits();

		index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		SolrParams sent = sentSearches().getFirst();
		assertEquals(1, readFiltersIn(sent));
		assertEquals(SEARCHING_USER + " " + GUEST, sent.get("esacl.principals"));
		assertEquals(SEARCHING_USER.toString(), sent.get("esacl.user"));
	}

	@Test
	public void sendQueryLeavesTheSearchOfAnAdminUnrestricted() throws Exception {
		callerSearching(true);
		solrReturnsHits();

		index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		SolrParams sent = sentSearches().getFirst();
		assertEquals(0, readFiltersIn(sent));
		assertNull(sent.get("esacl.principals"));
	}

	@Test
	public void sendQueryLeavesTheCallersQueryUnchanged() throws Exception {
		callerSearching(false);
		solrReturnsHits();
		SolrQuery query = new SolrQuery("*:*").setStart(20).setRows(5);
		query.setFacet(true);
		query.addFacetField("rdfType");

		index.sendQuery(query);

		// the REST layer passes this query on to facetCountsForLabels, which adds the filter itself
		assertNull(query.getFilterQueries());
		assertNull(query.get("esacl.principals"));
		assertEquals(Integer.valueOf(20), query.getStart());
		assertEquals(Integer.valueOf(5), query.getRows());
		assertEquals("true", query.get("facet"));
	}

	@Test
	public void sendQueryCountsAHitTheReadFilterAdmittedButTheAccessCheckDenied() throws Exception {
		deniedLocalHit(callerSearching(false), ENTRY_1_1);
		solrReturnsHits(ENTRY_1_1);

		QueryResult result = index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		assertTrue(result.getEntries().isEmpty());
		assertEquals(1, index.getReadFilterMismatchCount());
	}

	@Test
	public void sendQueryDoesNotCountADeniedHitOfAnUnrestrictedSearch() throws Exception {
		deniedLocalHit(contextManagerListing(), ENTRY_1_1);
		solrReturnsHits(ENTRY_1_1);

		index.sendQuery(new SolrQuery("*:*").setStart(0).setRows(10));

		// without a read filter, a denied hit is the expected post-filtering, not a disagreement with the filter
		assertEquals(0, index.getReadFilterMismatchCount());
	}

	@Test
	public void facetCountsForLabelsRestrictsTheCountsOnceForTheQueryTheSearchRan() throws Exception {
		callerSearching(false);
		solrReturnsHits();
		SolrQuery query = new SolrQuery("*:*").setStart(0).setRows(10);
		index.sendQuery(query);

		index.facetCountsForLabels(query, Map.of("metadata.predicate.literal_s.aaaa1111", List.of("Sverige")));

		SolrParams countRequest = sentSearches().getLast();
		assertEquals(1, countRequest.getParams("facet.query").length, "the count request must be the last one");
		assertEquals(1, readFiltersIn(countRequest));
		assertEquals(SEARCHING_USER + " " + GUEST, countRequest.get("esacl.principals"));
	}

	@Test
	public void hasFacetTermsStaysUnrestrictedForACallerWhoIsNotAnAdmin() throws Exception {
		callerSearching(false);
		String companion = "metadata.predicate.literal_l.abc12345";
		QueryResponse response = mock(QueryResponse.class);
		when(response.getFacetField(companion)).thenReturn(new FacetField(companion));
		when(solrServer.query(any(SolrQuery.class))).thenReturn(response);

		index.hasFacetTerms(companion);

		ArgumentCaptor<SolrQuery> probe = ArgumentCaptor.forClass(SolrQuery.class);
		verify(solrServer).query(probe.capture());
		// the probe answers whether the index has the field at all, which holds no entry's values
		assertNull(probe.getValue().getFilterQueries());
	}

	/**
	 * Facets depend on the query, not on the page, so the extra passes sendQuery makes to fill a page past the
	 * authorization filter must not ask Solr to compute them again. Before this was fixed, a facet request on the
	 * guest-reachable /search recomputed every bucket up to ten times and discarded all but the first.
	 */
	@Test
	public void sendQueryReportsFacetsOnceAndSwitchesThemOffAfterTheFirstPass() throws Exception {
		ContextManager contextManager = mock(ContextManager.class);
		when(contextManager.getEntry(any(URI.class))).thenReturn(null);
		RepositoryManager rm = mock(RepositoryManager.class);
		when(rm.getContextManager()).thenReturn(contextManager);
		Config config = new PropertiesConfiguration("EntryStore Test Configuration");
		when(rm.getConfiguration()).thenReturn(config);
		when(rm.getValueFactory()).thenReturn(SimpleValueFactory.getInstance());
		SolrClient server = mock(SolrClient.class);
		SolrSearchIndex searchIndex = new SolrSearchIndex(rm, server);
		try {
			FacetField facetField = new FacetField("rdfType");
			facetField.add("http://example.com/A", 7);
			// Two documents the ACL check discards, and a hit count large enough to make sendQuery ask again.
			SolrDocumentList documents = new SolrDocumentList();
			documents.setNumFound(500);
			for (String uri : List.of("http://localhost:8181/1/entry/1", "http://localhost:8181/1/entry/2")) {
				SolrDocument document = new SolrDocument();
				document.setField("uri", uri);
				documents.add(document);
			}
			QueryResponse response = mock(QueryResponse.class);
			when(response.getResults()).thenReturn(documents);
			when(response.getFacetFields()).thenReturn(List.of(facetField));
			// the same query object is re-sent, so the facet parameter is recorded at the moment of each call
			List<String> facetParamPerCall = new ArrayList<>();
			when(server.query(any(SolrQuery.class), eq(SolrRequest.METHOD.POST))).thenAnswer(invocation -> {
				facetParamPerCall.add(invocation.<SolrQuery>getArgument(0).get("facet"));
				return response;
			});

			SolrQuery query = new SolrQuery("*:*");
			query.setRows(50);
			query.setStart(0);
			query.setFacet(true);
			query.addFacetField("rdfType");

			QueryResult result = searchIndex.sendQuery(query);

			assertEquals(1, result.getFacetFields().size(), "a facet field must be reported once, not once per pass");
			assertEquals("rdfType", result.getFacetFields().getFirst().getName());
			assertTrue(facetParamPerCall.size() >= 2, "the test needs at least one fill pass after the first");
			assertEquals("true", facetParamPerCall.getFirst(), "the first pass must compute the facets");
			for (String later : facetParamPerCall.subList(1, facetParamPerCall.size())) {
				assertNull(later, "every pass after the first must ask Solr to skip faceting");
			}
		} finally {
			searchIndex.shutdown();
		}
	}

	/**
	 * The language facet filter reads a negative answer here as "this index was built before the companion field
	 * existed" and then answers unfiltered, so the probe must ask about the whole index, not the current result set:
	 * a result set whose labels all exceed the companion's length cap holds no term on a perfectly current index.
	 */
	@Test
	public void hasFacetTermsProbesTheWholeIndexWithoutFilters() throws Exception {
		String companion = "metadata.predicate.literal_l.abc12345";
		QueryResponse response = mock(QueryResponse.class);
		when(response.getFacetField(companion)).thenReturn(new FacetField(companion));
		when(solrServer.query(any(SolrQuery.class))).thenReturn(response);

		assertFalse(index.hasFacetTerms(companion));

		ArgumentCaptor<SolrQuery> probe = ArgumentCaptor.forClass(SolrQuery.class);
		verify(solrServer).query(probe.capture());
		assertEquals("*:*", probe.getValue().getQuery());
		assertNull(probe.getValue().getFilterQueries(), "the probe must not be scoped to the request's filters");
		assertEquals(Integer.valueOf(0), probe.getValue().getRows(), "the probe must not fetch documents");
		assertEquals(List.of(companion), List.of(probe.getValue().getFacetFields()));
		assertEquals("1", probe.getValue().get("facet.limit"), "one term is enough to answer the question");
		assertNull(probe.getValue().get("facet.matches"), "a term filter would defeat the purpose of the probe");
	}

	@Test
	public void hasFacetTermsCachesAPositiveAnswerButNotANegativeOne() throws Exception {
		String populated = "metadata.predicate.literal_l.populated";
		String empty = "metadata.predicate.literal_l.empty";
		FacetField populatedField = new FacetField(populated);
		populatedField.add("Sverige" + (char) 0x1F + "sv", 1);
		QueryResponse response = mock(QueryResponse.class);
		when(response.getFacetField(populated)).thenReturn(populatedField);
		when(response.getFacetField(empty)).thenReturn(new FacetField(empty));
		when(solrServer.query(any(SolrQuery.class))).thenReturn(response);

		assertTrue(index.hasFacetTerms(populated));
		assertTrue(index.hasFacetTerms(populated));
		assertFalse(index.hasFacetTerms(empty));
		assertFalse(index.hasFacetTerms(empty));

		// one request for the populated field, which cannot become empty again, and one per probe of the empty one
		verify(solrServer, times(3)).query(any(SolrQuery.class));
	}

	@Test
	public void hasFacetTermsFailsWhenSolrCannotBeReached() throws Exception {
		SolrServerException cause = new SolrServerException("Solr is down");
		when(solrServer.query(any(SolrQuery.class))).thenThrow(cause);

		SolrException thrown = assertThrows(SolrException.class,
				() -> index.hasFacetTerms("metadata.predicate.literal_l.abc12345"),
				"a failed probe must be neither a populated nor a stale answer");
		assertEquals(SolrException.ErrorCode.SERVICE_UNAVAILABLE.code, thrown.code());
		assertSame(cause, thrown.getCause());
	}

	@Test
	public void facetCountsForLabelsSendsOneLiteralUncachedClausePerLabelAndMapsTheCountsBackPerField() throws Exception {
		String titles = "metadata.predicate.literal_s.aaaa1111";
		String places = "related.metadata.predicate.literal_s.bbbb2222";
		QueryResponse response = mock(QueryResponse.class);
		Map<String, Integer> solrCounts = new LinkedHashMap<>();
		solrCounts.put("{!field cache=false f=" + titles + "}Sverige", 3);
		solrCounts.put("{!field cache=false f=" + titles + "}Norge", 0);
		solrCounts.put("{!field cache=false f=" + places + "}Sverige", 1);
		when(response.getFacetQuery()).thenReturn(solrCounts);
		when(solrServer.query(any(SolrQuery.class), eq(SolrRequest.METHOD.POST))).thenReturn(response);
		SolrQuery baseQuery = new SolrQuery("title:Sweden");
		baseQuery.setFilterQueries("public:true");
		baseQuery.setStart(40);
		baseQuery.addSort("modified", SolrQuery.ORDER.desc);
		baseQuery.addFacetField("rdfType");
		Map<String, List<String>> candidates = new LinkedHashMap<>();
		candidates.put(titles, List.of("Sverige", "Norge"));
		candidates.put(places, List.of("Sverige"));

		Map<String, Map<String, Long>> counts = index.facetCountsForLabels(baseQuery, candidates);

		assertEquals(Map.of("Sverige", 3L), counts.get(titles), "a label counted zero is dropped");
		assertEquals(Map.of("Sverige", 1L), counts.get(places), "the same label maps back to its own field");
		ArgumentCaptor<SolrQuery> sent = ArgumentCaptor.forClass(SolrQuery.class);
		verify(solrServer).query(sent.capture(), eq(SolrRequest.METHOD.POST));
		SolrQuery countQuery = sent.getValue();
		assertEquals(Set.copyOf(solrCounts.keySet()), Set.of(countQuery.getFacetQuery()));
		assertEquals("title:Sweden", countQuery.getQuery());
		assertEquals(List.of("public:true"), List.of(countQuery.getFilterQueries()));
		assertEquals(Integer.valueOf(0), countQuery.getRows());
		assertEquals("false", countQuery.get("expandMacros"), "labels are user text and must not be macro-expanded");
		assertNull(countQuery.getStart(), "only the query and the filters are reused");
		assertNull(countQuery.get("sort"), "only the query and the filters are reused");
		assertNull(countQuery.getFacetFields(), "only the query and the filters are reused");
		assertNull(countQuery.get("facet.mincount"), "facet.mincount has no effect on facet.query");
	}

	@Test
	public void facetCountsForLabelsKeepsLabelsThatLookLikeSolrSyntaxLiteral() throws Exception {
		String field = "metadata.predicate.literal_s.aaaa1111";
		List<String> labels = List.of("Price ${amount}", "${facet.query}", "{!lucene}*:*", "a, \"b\"");
		Map<String, Integer> solrCounts = new LinkedHashMap<>();
		labels.forEach(label -> solrCounts.put("{!field cache=false f=" + field + "}" + label, 1));
		QueryResponse response = mock(QueryResponse.class);
		when(response.getFacetQuery()).thenReturn(solrCounts);
		when(solrServer.query(any(SolrQuery.class), eq(SolrRequest.METHOD.POST))).thenReturn(response);

		Map<String, Map<String, Long>> counts = index.facetCountsForLabels(new SolrQuery("*:*"), Map.of(field, labels));

		assertEquals(Set.copyOf(labels), counts.get(field).keySet());
	}

	@Test
	public void facetCountsForLabelsSharesOneClauseBudgetAcrossTheFieldsInRankedOrder() throws Exception {
		List<String> manyLabels = new ArrayList<>();
		for (int i = 0; i < SolrSearchIndex.MAX_COUNT_CLAUSES; i++) {
			manyLabels.add("label" + i);
		}
		Map<String, List<String>> candidates = new LinkedHashMap<>();
		candidates.put("metadata.predicate.literal_s.aaaa1111", manyLabels);
		candidates.put("metadata.predicate.literal_s.bbbb2222", manyLabels);
		QueryResponse response = mock(QueryResponse.class);
		when(solrServer.query(any(SolrQuery.class), eq(SolrRequest.METHOD.POST))).thenReturn(response);

		index.facetCountsForLabels(new SolrQuery("*:*"), candidates);

		ArgumentCaptor<SolrQuery> sent = ArgumentCaptor.forClass(SolrQuery.class);
		verify(solrServer).query(sent.capture(), eq(SolrRequest.METHOD.POST));
		List<String> clauses = List.of(sent.getValue().getFacetQuery());
		assertEquals(SolrSearchIndex.MAX_COUNT_CLAUSES, clauses.size(), "one request carries at most the budget");
		int half = SolrSearchIndex.MAX_COUNT_CLAUSES / 2;
		assertEquals(half, clauses.stream().filter(c -> c.contains("aaaa1111")).count());
		assertTrue(clauses.contains("{!field cache=false f=metadata.predicate.literal_s.bbbb2222}label" + (half - 1)),
				"each field keeps the head of its ranked candidates");
		assertFalse(clauses.contains("{!field cache=false f=metadata.predicate.literal_s.bbbb2222}label" + half));
	}

	@Test
	public void facetCountsForLabelsFailsWhenSolrCannotBeReached() throws Exception {
		SolrServerException cause = new SolrServerException("Solr is down");
		when(solrServer.query(any(SolrQuery.class), eq(SolrRequest.METHOD.POST))).thenThrow(cause);

		SolrException thrown = assertThrows(SolrException.class, () -> index.facetCountsForLabels(new SolrQuery("*:*"),
				Map.of("metadata.predicate.literal_s.aaaa1111", List.of("Sverige"))),
				"a failure must not look like an empty facet");
		assertEquals(SolrException.ErrorCode.SERVICE_UNAVAILABLE.code, thrown.code());
		assertSame(cause, thrown.getCause());
	}

	@Test
	public void facetCountsForLabelsPropagatesASolrRejection() throws Exception {
		RemoteSolrException rejection = new RemoteSolrException("localhost", 400, "Request template exceeded max nesting", null);
		when(solrServer.query(any(SolrQuery.class), eq(SolrRequest.METHOD.POST))).thenThrow(rejection);

		SolrException thrown = assertThrows(SolrException.class, () -> index.facetCountsForLabels(new SolrQuery("*:*"),
				Map.of("metadata.predicate.literal_s.aaaa1111", List.of("Sverige"))));
		assertSame(rejection, thrown);
	}

	@Test
	public void facetCountsForLabelsSendsNothingWithoutCandidates() throws Exception {
		Map<String, Map<String, Long>> counts = index.facetCountsForLabels(new SolrQuery("*:*"),
				Map.of("metadata.predicate.literal_s.aaaa1111", List.of()));

		assertEquals(Map.of("metadata.predicate.literal_s.aaaa1111", Map.of()), counts);
		verify(solrServer, never()).query(any(SolrQuery.class), any(SolrRequest.METHOD.class));
	}

	@Disabled("To be implemented")
	@Test
	public void testExtractFulltext() throws Exception {
		// TODO
	}

	@Test
	public void reindexWithANullContextFailsOnTheCallingThreadAndRegistersNothing() {
		assertThrows(IllegalArgumentException.class, () -> index.reindex(null));

		assertTrue(reindexingMap.isEmpty(), "a rejected reindex must not leave a dead entry that keeps isIndexing() true");
	}

	@Test
	public void reindexRemovesItsRegistrationWhenTheWorkerFails() throws Exception {
		URI ctx = URI.create("http://localhost:8181/_contexts/entry/failing");
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		when(rm.getContextManager()).thenAnswer(invocation -> {
			started.countDown();
			assertTrue(release.await(10, TimeUnit.SECONDS));
			throw new IllegalStateException("Simulated context lookup failure");
		});

		try {
			index.reindex(ctx);
			assertTrue(started.await(10, TimeUnit.SECONDS));
			Future<?> worker = reindexingMap.get(ctx);
			assertNotNull(worker);
			release.countDown();
			worker.get(10, TimeUnit.SECONDS);

			assertFalse(index.isIndexing(ctx));
			assertFalse(index.isIndexing());
		} finally {
			release.countDown();
		}
	}

	@Test
	public void cancelledReindexCannotRemoveItsReplacementRegistration() throws Exception {
		URI ctx = URI.create("http://localhost:8181/_contexts/entry/replaced");
		CountDownLatch firstStarted = new CountDownLatch(1);
		CountDownLatch replacementStarted = new CountDownLatch(1);
		CountDownLatch releaseReplacement = new CountDownLatch(1);
		AtomicInteger calls = new AtomicInteger();
		when(rm.getContextManager()).thenAnswer(invocation -> {
			if (calls.incrementAndGet() == 1) {
				firstStarted.countDown();
				try {
					new CountDownLatch(1).await(10, TimeUnit.SECONDS);
				} catch (InterruptedException expected) {
					throw new IllegalStateException("First reindex cancelled", expected);
				}
			} else {
				replacementStarted.countDown();
				assertTrue(releaseReplacement.await(10, TimeUnit.SECONDS));
			}
			throw new IllegalStateException("Simulated context lookup failure");
		});

		try {
			index.reindex(ctx);
			assertTrue(firstStarted.await(10, TimeUnit.SECONDS));
			index.reindex(ctx);
			assertTrue(replacementStarted.await(10, TimeUnit.SECONDS));

			assertTrue(index.isIndexing(ctx));
			Future<?> replacement = reindexingMap.get(ctx);
			assertNotNull(replacement);
			releaseReplacement.countDown();
			replacement.get(10, TimeUnit.SECONDS);
			assertFalse(index.isIndexing(ctx));
		} finally {
			releaseReplacement.countDown();
		}
	}
}
