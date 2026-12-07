/*
 * Copyright (c) 2007-2026 MetaSolutions AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.entrystore.impl;

import org.apache.commons.codec.digest.DigestUtils;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.vocabulary.DCTERMS;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.entrystore.AuthorizationException;
import org.entrystore.Context;
import org.entrystore.Data;
import org.entrystore.Entry;
import org.entrystore.EntryType;
import org.entrystore.GraphType;
import org.entrystore.List;
import org.entrystore.PrincipalManager.AccessProperty;
import org.entrystore.QuotaException;
import org.entrystore.ResourceType;
import org.entrystore.repository.RepositoryEvent;
import org.entrystore.repository.RepositoryEventObject;
import org.entrystore.repository.RepositoryException;
import org.entrystore.repository.RepositoryListener;
import org.entrystore.repository.config.Settings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

public class ListImplTest extends AbstractCoreTest {

	/** Names the second writer so the spy can tell the two threads' validation calls apart. */
	private static final String CONTENDER = "monitor-contender";

	@Test
	public void singleOccurrenceOfChild() {
		// Use the Donald user.
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry list = duck.createResource(null, GraphType.List, null, null);
		Entry child = duck.createLink(null, URI.create("https://slashdot.org/"), null);

		// Ok the first time.
		((List) list.getResource()).addChild(child.getEntryURI());

		// Should fail second time.
		assertThrows(RepositoryException.class, () -> ((List) list.getResource()).addChild(child.getEntryURI()));
	}

	@Test
	public void addChildPersistsToRepositoryAndCache() {
		// Use the Donald user.
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry list = duck.createResource(null, GraphType.List, null, null);
		Entry child = duck.createLink(null, URI.create("https://slashdot.org/"), null);

		((List) list.getResource()).addChild(child.getEntryURI());

		// The list instance that performed the add reflects it in its in-memory cache.
		assertTrue(((List) list.getResource()).getChildren().contains(child.getEntryURI()));

		// Evict the entry so getByEntryURI rebuilds a fresh ListImpl that loads its children straight from the
		// committed RDF, proving the add was actually persisted (not just cached) and that the two agree.
		((ContextImpl) duck).softCache.remove(list);
		List reloaded = (List) duck.getByEntryURI(list.getEntryURI()).getResource();
		assertEquals(1, reloaded.getChildren().size());
		assertTrue(reloaded.getChildren().contains(child.getEntryURI()));
	}

	@Test
	public void singleOccurrenceOfChild2() {
		// Use the Donald user.
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry list = duck.createResource(null, GraphType.List, null, null);
		Entry child = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		java.util.List<URI> children = new ArrayList<>();
		children.add(child.getEntryURI());
		children.add(child.getEntryURI());

		assertThrows(RepositoryException.class, () -> ((List) list.getResource()).setChildren(children));
	}

	@Test
	public void singleParentOfList() {
		// Use the Donald user.
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry parentList1 = duck.createResource(null, GraphType.List, null, null);
		Entry parentList2 = duck.createResource(null, GraphType.List, null, null);
		Entry childList = duck.createResource(null, GraphType.List, null, null);

		// Adding a list to a parent list should be ok.
		((List) parentList1.getResource()).addChild(childList.getEntryURI());

		// Adding a list to a second parent list should fail.
		assertThrows(RepositoryException.class,
			() -> ((List) parentList2.getResource()).addChild(childList.getEntryURI()));

	}

	@Test
	public void singleParentOfLis2() {
		// Use the Donald user.
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry parentList1 = duck.createResource(null, GraphType.List, null, null);
		Entry parentList2 = duck.createResource(null, GraphType.List, null, null);
		Entry childList = duck.createResource(null, GraphType.List, null, null);
		((List) parentList1.getResource()).addChild(childList.getEntryURI()); // Adding a list to a parent list should be ok.
		java.util.List<URI> children = new ArrayList<>();
		children.add(childList.getEntryURI());

		assertThrows(RepositoryException.class, () -> ((List) parentList2.getResource()).setChildren(children));

	}

	@Test
	public void moveEntryBetweenLists() throws IOException, QuotaException {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listE1 = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry listE2 = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry linkEntry = duck.createLink(null, URI.create("https://slashdot.org/"), listE1.getResourceURI());

		((List) listE2.getResource()).moveEntryHere(linkEntry.getEntryURI(), listE1.getEntryURI(), false);
		assertEquals(0, ((List) listE1.getResource()).getChildren().size());
		assertEquals(1, ((List) listE2.getResource()).getChildren().size());
	}

	@Test
	public void moveEntryHereRemovingFromAllListsInSameContext() throws QuotaException, IOException {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry sourceList1 = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry sourceList2 = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry targetList = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry linkEntry = duck.createLink(null, URI.create("https://slashdot.org/"), sourceList1.getResourceURI());
		((List) sourceList2.getResource()).addChild(linkEntry.getEntryURI());

		// The same-context remove-from-all-lists branch is only reached when fromList does not resolve to an
		// existing entry (a literal null URI is rejected earlier), so pass a well-formed but non-existent list URI.
		URI unresolvedFromList = URI.create(rm.getRepositoryURL() + "duck/entry/_does_not_exist_");
		((List) targetList.getResource()).moveEntryHere(linkEntry.getEntryURI(), unresolvedFromList, true);

		// The branch resolves each source list by its resource URI, which replaces the soft-cache instances,
		// so the references above are stale; re-fetch by entry URI to read the committed repository state.
		assertEquals(0, ((List) duck.getByEntryURI(sourceList1.getEntryURI()).getResource()).getChildren().size());
		assertEquals(0, ((List) duck.getByEntryURI(sourceList2.getEntryURI()).getResource()).getChildren().size());
		List targetAfterMove = (List) duck.getByEntryURI(targetList.getEntryURI()).getResource();
		assertEquals(1, targetAfterMove.getChildren().size());
		assertTrue(targetAfterMove.getChildren().contains(linkEntry.getEntryURI()));
	}

	@Test
	public void moveEntryBetweenLists_ofAnEntryTheUserMayNotRead_isRefusedAsUnauthorized() {
		URI mickey = pm.getPrincipalEntry("Mickey").getResourceURI();
		pm.setAuthenticatedUserURI(mickey);
		Context mouse = cm.getContext("mouse");
		Entry sourceList = mouse.createResource(null, GraphType.List, null, null);
		Entry targetList = mouse.createResource(null, GraphType.List, null, null);
		Entry original = mouse.createLink(null, URI.create("https://slashdot.org/"), sourceList.getResourceURI());
		original.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, mickey);
		// Donald may write both lists, through friendsOfMickey, but the entry's own ACL leaves him out
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());

		assertThrows(AuthorizationException.class, () -> ((List) targetList.getResource())
			.moveEntryHere(original.getEntryURI(), sourceList.getEntryURI(), false));

		assertEquals(java.util.List.of(), reload(mouse, targetList).getChildren());
		assertEquals(java.util.List.of(original.getEntryURI()), reload(mouse, sourceList).getChildren());
	}

	@Test
	public void moveEntryBetweenLists_fromAListTheUserMayNotRead_isRefusedAsUnauthorized() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Mickey").getResourceURI());
		Context mouse = cm.getContext("mouse");
		Entry sourceList = mouse.createResource(null, GraphType.List, null, null);
		Entry targetList = mouse.createResource(null, GraphType.List, null, null);
		Entry link = mouse.createLink(null, URI.create("https://slashdot.org/"), sourceList.getResourceURI());
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		// set after the link is created, which would otherwise copy it; Donald may read the entry and write both
		// lists, but the source list's own ACL does not let him read it
		sourceList.addAllowedPrincipalsFor(AccessProperty.WriteResource, donald);
		pm.setAuthenticatedUserURI(donald);

		assertThrows(AuthorizationException.class, () -> ((List) targetList.getResource())
			.moveEntryHere(link.getEntryURI(), sourceList.getEntryURI(), false));

		assertEquals(java.util.List.of(), reload(mouse, targetList).getChildren());
		assertEquals(java.util.List.of(link.getEntryURI()), reload(mouse, sourceList).getChildren());
	}

	@Test
	public void moveEntryBetweenListsInDifferentContexts() throws IOException, QuotaException {
		// Use the Donald user.
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Context mouse = cm.getContext("mouse");
		Entry listE1 = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry linkEntry = duck.createLink(null, URI.create("https://slashdot.org/"), listE1.getResourceURI());

		Entry listE2 = mouse.createResource(null, GraphType.List, null, null); // since owner
		Entry newEntry = ((List) listE2.getResource()).moveEntryHere(linkEntry.getEntryURI(), listE1.getEntryURI(), true);
		assertNull(duck.getByEntryURI(linkEntry.getEntryURI()));
		assertEquals(newEntry.getContext(), mouse);
		assertEquals(1, ((List) listE2.getResource()).getChildren().size());
	}

	/**
	 * Creates an entry of the given type in the given list. The four create methods differ in arity, so
	 * the cross-context copy and move tests share this one dispatch rather than repeating it.
	 * <p>
	 * Local entries are NamedResource so these tests need no data folder;
	 * {@link #moveFileEntryBetweenContexts_carriesTheDataFileOver} covers the InformationResource path.
	 */
	private Entry createOfType(Context context, EntryType entryType, URI listURI) {
		return switch (entryType) {
			case Local -> context.createResource(null, GraphType.None, ResourceType.NamedResource, listURI);
			case Link -> context.createLink(null, URI.create("https://slashdot.org/"), listURI);
			case Reference -> context.createReference(null, URI.create("https://reddit.com/"),
				URI.create("https://example.com/md1"), listURI);
			case LinkReference -> context.createLinkReference(null, URI.create("https://digg.com/"),
				URI.create("https://example.com/md2"), listURI);
		};
	}

	/** The two lists a cross-context copy or move runs between, as Donald, who owns both contexts. */
	private record CrossContextLists(Context source, Context target, Entry sourceList, Entry targetList) {}

	private CrossContextLists listsInTwoContexts() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Context mouse = cm.getContext("mouse");
		return new CrossContextLists(duck, mouse,
			duck.createResource(null, GraphType.List, null, null),   // since owner
			mouse.createResource(null, GraphType.List, null, null)); // since owner
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(value = EntryType.class, names = {"Local", "Link", "LinkReference"})
	public void moveEntryBetweenContexts_preservesEntryType(EntryType entryType) throws IOException, QuotaException {
		CrossContextLists lists = listsInTwoContexts();
		Entry original = createOfType(lists.source(), entryType, lists.sourceList().getResourceURI());

		Entry moved = ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true);

		assertEquals(entryType, moved.getEntryType());
		assertEquals(lists.target(), moved.getContext());
		assertNull(lists.source().getByEntryURI(original.getEntryURI()));
		assertTrue(((List) lists.targetList().getResource()).getChildren().contains(moved.getEntryURI()));
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(value = EntryType.class, names = {"Local", "Link", "LinkReference"})
	public void copyEntryBetweenContexts_preservesEntryTypeAndLeavesTheOriginal(EntryType entryType)
		throws IOException, QuotaException {
		CrossContextLists lists = listsInTwoContexts();
		Entry original = createOfType(lists.source(), entryType, lists.sourceList().getResourceURI());

		Entry copy = ((ListImpl) lists.targetList().getResource()).copyEntryHere((EntryImpl) original);

		assertEquals(entryType, copy.getEntryType());
		assertEquals(lists.target(), copy.getContext());
		assertNotNull(lists.source().getByEntryURI(original.getEntryURI()));
	}

	@Test
	public void copyReferenceBetweenContexts_failsBecauseAReferenceHasNoLocalMetadata() {
		CrossContextLists lists = listsInTwoContexts();
		Entry original = createOfType(lists.source(), EntryType.Reference, lists.sourceList().getResourceURI());
		Set<URI> targetEntries = lists.target().getEntries();

		// pins today's behaviour, not the intended one: copyGraphs dereferences getLocalMetadata(),
		// which initMetadataObjects never creates for a Reference, and _copyEntryHere wraps the
		// resulting NPE. Pre-existing, tracked separately - asserted here so the Reference arm of
		// createCopyHere is exercised at all.
		assertThrows(RepositoryException.class,
			() -> ((ListImpl) lists.targetList().getResource()).copyEntryHere((EntryImpl) original));

		// the partial copy is removed again
		assertEquals(java.util.List.of(), reload(lists.target(), lists.targetList()).getChildren());
		assertEquals(targetEntries, lists.target().getEntries());
	}

	@Test
	public void moveLinkBetweenContexts_keepsTheExternalResourceURI() throws IOException, QuotaException {
		CrossContextLists lists = listsInTwoContexts();
		Entry original = createOfType(lists.source(), EntryType.Link, lists.sourceList().getResourceURI());
		URI resourceURI = original.getResourceURI();

		Entry moved = ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true);

		// a link points at a resource outside the context, so the move must not rewrite it;
		// a Local entry's resource URI is context-local and is regenerated instead
		assertEquals(resourceURI, moved.getResourceURI());
	}

	@Test
	public void moveLinkReferenceBetweenContexts_keepsTheExternalMetadataURI() throws IOException, QuotaException {
		CrossContextLists lists = listsInTwoContexts();
		Entry original = createOfType(lists.source(), EntryType.LinkReference, lists.sourceList().getResourceURI());
		URI externalMetadataURI = original.getExternalMetadataURI();

		Entry moved = ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true);

		// the external metadata URI must survive the create dispatch the move goes through
		assertEquals(externalMetadataURI, moved.getExternalMetadataURI());
	}

	@Test
	public void moveFileEntryBetweenContexts_carriesTheDataFileOver(@TempDir Path tempDataDir) throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		Entry original = fileIn(lists.source(), lists.sourceList(), "payload");

		Entry moved = ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true);

		assertDataReads("payload", lists.target(), moved);
		assertEquals(DigestUtils.sha256Hex("payload"), ((DataImpl) moved.getResource()).readDigest());
	}

	@Test
	public void moveNamedResourceWithDataBetweenContexts_carriesTheDataFileOver(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		// any local entry of graph type None can hold data, whatever its resource type
		Entry original = lists.source().createResource(null, GraphType.None, ResourceType.NamedResource,
			lists.sourceList().getResourceURI());
		((Data) original.getResource()).setData(new ByteArrayInputStream("payload".getBytes(StandardCharsets.UTF_8)));

		Entry moved = ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true);

		assertDataReads("payload", lists.target(), moved);
	}

	@Test
	public void copyFileEntryBetweenContexts_givesTheCopyTheSizeOfItsDataFile(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		Entry original = fileIn(lists.source(), lists.sourceList(), "payload");
		// a stored size that the file does not have must not reach the copy
		original.setFileSize(1L);

		EntryImpl copy = ((ListImpl) lists.targetList().getResource()).copyEntryHere((EntryImpl) original);

		copy.load();
		assertEquals("payload".length(), copy.getFileSize());
	}

	@Test
	public void copyEmptyFileEntryBetweenContexts_givesTheCopyASizeOfZero(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		Entry original = fileIn(lists.source(), lists.sourceList(), "");
		original.setFileSize(1L);

		EntryImpl copy = ((ListImpl) lists.targetList().getResource()).copyEntryHere((EntryImpl) original);

		copy.load();
		assertEquals(0L, copy.getFileSize(), "0, not the -1 of an entry without a size");
		assertDataReads("", lists.target(), copy);
	}

	@Test
	public void moveFileEntryWithoutDataBetweenContexts_movesTheEntry(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		Entry original = lists.source().createResource(null, GraphType.None,
			ResourceType.InformationResource, lists.sourceList().getResourceURI());

		Entry moved = ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true);

		assertEquals(lists.target(), moved.getContext());
		assertNull(lists.source().getByEntryURI(original.getEntryURI()));
		assertNull(((Data) moved.getResource()).getDataFile());
	}

	@Test
	public void moveFileEntryBetweenContexts_aboveTheTargetQuota_throwsAndKeepsTheSource(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		CrossContextLists lists = listsInTwoContextsWithTargetQuota(tempDataDir, 1);
		Entry original = fileIn(lists.source(), lists.sourceList(), "payload");
		Set<URI> targetEntries = lists.target().getEntries();

		assertThrows(QuotaException.class, () -> ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true));

		assertDataReads("payload", lists.source(), original);
		assertNoCopyLeft(lists, targetEntries, tempDataDir);
	}

	@Test
	public void moveFileEntryBetweenContexts_failingDataCopy_throwsAndKeepsTheSource(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		Entry original = fileIn(lists.source(), lists.sourceList(), "payload");
		Set<URI> targetEntries = lists.target().getEntries();
		failDataMoveInto(lists.target(), 1);

		assertThrows(IOException.class, () -> ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true));

		assertEquals(pm.getPrincipalEntry("Donald").getResourceURI(), pm.getAuthenticatedUserURI(),
			"the rollback must restore the caller");
		assertDataReads("payload", lists.source(), original);
		assertNoCopyLeft(lists, targetEntries, tempDataDir);
	}

	@Test
	public void moveFileEntryBetweenContexts_copiesTheDataBeforeTheAclThatWouldDenyIt(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		Entry original = fileIn(lists.source(), lists.sourceList(), "payload");
		// the copy takes over this ACL with its graphs, after which Donald may no longer write its data
		original.addAllowedPrincipalsFor(AccessProperty.WriteResource, pm.getPrincipalEntry("Mickey").getResourceURI());
		original.addAllowedPrincipalsFor(AccessProperty.WriteMetadata, pm.getPrincipalEntry("Donald").getResourceURI());

		Entry moved = ((List) lists.targetList().getResource())
			.moveEntryHere(original.getEntryURI(), lists.sourceList().getEntryURI(), true);

		pm.setAuthenticatedUserURI(pm.getAdminUser().getURI());
		assertDataReads("payload", lists.target(), moved);
	}

	@Test
	public void moveEntryBetweenContexts_withoutReadOnTheSourceData_isRefusedAsUnauthorized(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		URI mickey = pm.getPrincipalEntry("Mickey").getResourceURI();
		pm.setAuthenticatedUserURI(mickey);
		Context mouse = cm.getContext("mouse");
		Entry sourceList = mouse.createResource(null, GraphType.List, null, null);
		Entry original = fileIn(mouse, sourceList, "payload");
		original.addAllowedPrincipalsFor(AccessProperty.ReadResource, mickey);
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		// so that the move gets past looking the entry up, to the copy of its data
		original.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, donald);
		// Donald may write the source list, through friendsOfMickey, but not read the file
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry targetList = duck.createResource(null, GraphType.List, null, null);

		assertThrows(AuthorizationException.class, () -> ((List) targetList.getResource())
			.moveEntryHere(original.getEntryURI(), sourceList.getEntryURI(), false));

		assertEquals(java.util.List.of(), reload(duck, targetList).getChildren());
		assertEquals(java.util.List.of(original.getEntryURI()), reload(mouse, sourceList).getChildren());
	}

	@Test
	public void moveEntryWithoutDataBetweenContexts_needsNoReadAccessToItsData(@TempDir Path tempDataDir)
		throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Mickey").getResourceURI());
		Context mouse = cm.getContext("mouse");
		Entry sourceList = mouse.createResource(null, GraphType.List, null, null);
		Entry original = mouse.createResource(null, GraphType.None, ResourceType.NamedResource,
			sourceList.getResourceURI());
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		// Donald may read the metadata, which the copy needs, but not the resource
		original.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, donald);
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry targetList = duck.createResource(null, GraphType.List, null, null);

		Entry moved = ((List) targetList.getResource())
			.moveEntryHere(original.getEntryURI(), sourceList.getEntryURI(), false);

		assertEquals(java.util.List.of(moved.getEntryURI()), reload(duck, targetList).getChildren());
		assertEquals(java.util.List.of(), reload(mouse, sourceList).getChildren());
	}

	@Test
	public void moveFolderBetweenContexts_aboveTheTargetQuota_removesThePartialCopyAndKeepsTheSource(
		@TempDir Path tempDataDir) throws IOException, QuotaException {
		// the first file fits and is copied; the nested one exceeds the quota on its own and is refused
		CrossContextLists lists = listsInTwoContextsWithTargetQuota(tempDataDir, 10);
		Folder folder = folderIn(lists.source(), lists.sourceList(), "small", "too large for the quota");
		Set<URI> targetEntries = lists.target().getEntries();

		assertThrows(QuotaException.class, () -> ((List) lists.targetList().getResource())
			.moveEntryHere(folder.folder().getEntryURI(), lists.sourceList().getEntryURI(), true));

		assertEquals(java.util.List.of(folder.firstFile().getEntryURI(), folder.sublist().getEntryURI()),
			reload(lists.source(), folder.folder()).getChildren());
		assertDataReads("small", lists.source(), folder.firstFile());
		assertDataReads("too large for the quota", lists.source(), folder.nestedFile());
		assertNoCopyLeft(lists, targetEntries, tempDataDir);
	}

	@Test
	public void moveFolderBetweenContexts_failingDataCopy_removesThePartialCopyAndKeepsTheSource(
		@TempDir Path tempDataDir) throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		CrossContextLists lists = listsInTwoContexts();
		Folder folder = folderIn(lists.source(), lists.sourceList(), "first", "nested");
		Set<URI> targetEntries = lists.target().getEntries();
		failDataMoveInto(lists.target(), 2);

		assertThrows(IOException.class, () -> ((List) lists.targetList().getResource())
			.moveEntryHere(folder.folder().getEntryURI(), lists.sourceList().getEntryURI(), true));

		assertEquals(pm.getPrincipalEntry("Donald").getResourceURI(), pm.getAuthenticatedUserURI(),
			"the rollback must restore the caller");
		assertEquals(java.util.List.of(folder.firstFile().getEntryURI(), folder.sublist().getEntryURI()),
			reload(lists.source(), folder.folder()).getChildren());
		assertDataReads("first", lists.source(), folder.firstFile());
		assertDataReads("nested", lists.source(), folder.nestedFile());
		assertNoCopyLeft(lists, targetEntries, tempDataDir);
	}

	@Test
	public void moveFolderBetweenContexts_failingDataCopy_keepsWhatOthersAddedToThePartialCopy(
		@TempDir Path tempDataDir) throws IOException, QuotaException {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Mickey").getResourceURI());
		Entry unlisted = cm.getContext("mouse").createLink(null, URI.create("https://slashdot.org/"), null);
		CrossContextLists lists = listsInTwoContexts();
		Folder folder = folderIn(lists.source(), lists.sourceList(), "first", "nested");
		Set<URI> targetEntries = lists.target().getEntries();
		// while the folder is copied, an entry the copy did not create is added to the copied folder
		failDataMoveInto(lists.target(), 2, () -> {
			URI folderCopy = reload(lists.target(), lists.targetList()).getChildren().getFirst();
			((List) lists.target().getByEntryURI(folderCopy).getResource()).addChild(unlisted.getEntryURI());
		});

		assertThrows(IOException.class, () -> ((List) lists.targetList().getResource())
			.moveEntryHere(folder.folder().getEntryURI(), lists.sourceList().getEntryURI(), true));

		assertNotNull(lists.target().getByEntryURI(unlisted.getEntryURI()), "the rollback must not remove it");
		assertNoCopyLeft(lists, targetEntries, tempDataDir);
	}

	@Test
	public void moveFolderBetweenContexts_withoutAdministerOnTheSourceContext_failsBeforeCopying() {
		// Donald may write to mouse, through friendsOfMickey, but only Mickey administers it
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context mouse = cm.getContext("mouse");
		Context duck = cm.getContext("duck");
		Entry sourceList = mouse.createResource(null, GraphType.List, null, null);
		Entry folder = mouse.createResource(null, GraphType.List, null, sourceList.getResourceURI());
		Entry child = mouse.createLink(null, URI.create("https://slashdot.org/"), folder.getResourceURI());
		Entry targetList = duck.createResource(null, GraphType.List, null, null);

		assertThrows(AuthorizationException.class, () -> ((List) targetList.getResource())
			.moveEntryHere(folder.getEntryURI(), sourceList.getEntryURI(), true));

		assertEquals(java.util.List.of(), reload(duck, targetList).getChildren());
		assertEquals(java.util.List.of(child.getEntryURI()), reload(mouse, folder).getChildren());
	}

	@Test
	public void removeTree_withoutAdministerOnTheContext_isRefusedAndSchedulesNothing() throws Exception {
		// Donald may write to mouse, through friendsOfMickey, but only Mickey administers it; the removal in the
		// background checks no access of its own
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context mouse = cm.getContext("mouse");
		Entry root = mouse.createResource(null, GraphType.List, null, null);
		Entry member = mouse.createLink(null, URI.create("https://slashdot.org/"), root.getResourceURI());

		assertThrows(AuthorizationException.class, () -> ((List) root.getResource()).removeTree());
		awaitTreeRemovals();

		ListTreeRemover remover = ((ContextManagerImpl) cm).listTreeRemover;
		assertFalse(remover.isBeingRemoved(rm.getValueFactory().createIRI(root.getEntryURI().toString())),
				"nothing is scheduled or marked");
		assertNotNull(mouse.getByEntryURI(member.getEntryURI()));
	}

	@Test
	public void moveEntryBetweenContexts_withoutRightToRemoveTheSource_failsBeforeCopying() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Mickey").getResourceURI());
		Context mouse = cm.getContext("mouse");
		Entry sourceList = mouse.createResource(null, GraphType.List, null, null);
		Entry original = mouse.createLink(null, URI.create("https://slashdot.org/"), sourceList.getResourceURI());
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		// its own ACL lets Donald look the entry up; without one, the entry would grant Administer to anyone who may
		// write to mouse, as Donald may
		original.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, donald);
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry targetList = duck.createResource(null, GraphType.List, null, null);

		assertThrows(AuthorizationException.class, () -> ((List) targetList.getResource())
			.moveEntryHere(original.getEntryURI(), sourceList.getEntryURI(), true));

		assertEquals(java.util.List.of(), reload(duck, targetList).getChildren());
		assertNotNull(mouse.getByEntryURI(original.getEntryURI()));
	}

	/**
	 * The lists of {@link #listsInTwoContexts()} in a repository that keeps data in {@code dataDir} and enforces
	 * quotas, with the target context limited to {@code targetQuota} bytes.
	 */
	private CrossContextLists listsInTwoContextsWithTargetQuota(Path dataDir, long targetQuota) {
		restartWithQuotas(dataDir);
		pm.setAuthenticatedUserURI(pm.getAdminUser().getURI());
		cm.getContext("mouse").setQuota(targetQuota);
		return listsInTwoContexts();
	}

	private static Entry fileIn(Context context, Entry list, String content) throws IOException, QuotaException {
		Entry file = context.createResource(null, GraphType.None, ResourceType.InformationResource,
			list.getResourceURI());
		((Data) file.getResource()).setData(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
		return file;
	}

	/** A folder holding a file and then a list with a second file, so that a copy can fail part-way. */
	private record Folder(Entry folder, Entry firstFile, Entry sublist, Entry nestedFile) {}

	private static Folder folderIn(Context context, Entry list, String firstContent, String nestedContent)
		throws IOException, QuotaException {
		Entry folder = context.createResource(null, GraphType.List, null, list.getResourceURI());
		Entry firstFile = fileIn(context, folder, firstContent);
		Entry sublist = context.createResource(null, GraphType.List, null, folder.getResourceURI());
		return new Folder(folder, firstFile, sublist, fileIn(context, sublist, nestedContent));
	}

	/** Makes the {@code n}th move of a data file into the data folder of {@code context} fail, as a full disk does. */
	private void failDataMoveInto(Context context, int n) {
		failDataMoveInto(context, n, () -> {});
	}

	/** As {@link #failDataMoveInto(Context, int)}, running {@code beforeFailing} first. */
	private void failDataMoveInto(Context context, int n, Runnable beforeFailing) {
		String contextFolder = context.getEntry().getId();
		AtomicInteger dataMoves = new AtomicInteger();
		DataImpl.fileMover = (source, target) -> {
			if (target.getParent().getFileName().toString().equals(contextFolder)
				&& !target.getFileName().toString().endsWith(DataImpl.SHA_256_POSTFIX)
				&& dataMoves.incrementAndGet() == n) {
				beforeFailing.run();
				throw new IOException("No space left on device");
			}
			originalFileMover.move(source, target);
		};
	}

	private static void assertDataReads(String expected, Context context, Entry entry) throws IOException {
		Entry current = context.getByEntryURI(entry.getEntryURI());
		assertNotNull(current, "the entry must still resolve");
		try (InputStream data = ((Data) current.getResource()).getData()) {
			assertEquals(expected, new String(data.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	/**
	 * Asserts that a failed move left nothing behind in the target: no member of the target list, no entry the
	 * target context did not hold before, and no file in its data folder.
	 */
	private static void assertNoCopyLeft(CrossContextLists lists, Set<URI> targetEntriesBefore, Path dataDir)
		throws IOException {
		assertEquals(java.util.List.of(), reload(lists.target(), lists.targetList()).getChildren());
		assertEquals(targetEntriesBefore, lists.target().getEntries());
		try (Stream<Path> files = Files.list(dataDir.resolve(lists.target().getEntry().getId()))) {
			assertEquals(java.util.List.of(), files.toList());
		}
	}

	@Test
	public void ownerRemoveTree() throws Exception {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listE1 = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry listE2 = duck.createResource(null, GraphType.List, null, listE1.getResourceURI()); // since owner
		Entry listE3 = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry linkEntry = duck.createLink(null, URI.create("https://slashdot.org/"), listE1.getResourceURI());
		Entry linkEntry2 = duck.createLink(null, URI.create("https://digg.com/"), listE2.getResourceURI());
		Entry linkEntry3 = duck.createLink(null, URI.create("https://reddit.com/"), listE3.getResourceURI());
		((List) listE1.getResource()).removeTree();
		awaitTreeRemovals();
		assertNull(duck.getByEntryURI(listE1.getEntryURI()));
		assertNull(duck.getByEntryURI(listE2.getEntryURI()));
		assertNull(duck.getByEntryURI(linkEntry.getEntryURI()));
		assertNull(duck.getByEntryURI(linkEntry2.getEntryURI()));
		assertNotNull(duck.getByEntryURI(listE3.getEntryURI()));
		assertNotNull(duck.getByEntryURI(linkEntry3.getEntryURI()));
	}


	@Test
	public void copyStringEntryBetweenContexts_rekeysTheMetadataAndCarriesTheString() throws IOException, QuotaException {
		CrossContextLists lists = listsInTwoContexts();
		Entry original = lists.source().createResource(null, GraphType.String, null, lists.sourceList().getResourceURI());
		((StringResource) original.getResource()).setString("carried over");
		ValueFactory vf = rm.getValueFactory();
		IRI originalResource = vf.createIRI(original.getResourceURI().toString());
		Model metadata = new LinkedHashModel();
		metadata.add(originalResource, DCTERMS.TITLE, vf.createLiteral("a title"));
		original.getLocalMetadata().setGraph(metadata);

		Entry copy = ((ListImpl) lists.targetList().getResource()).copyEntryHere((EntryImpl) original);

		Model copiedMetadata = copy.getLocalMetadata().getGraph();
		assertTrue(copiedMetadata.contains(vf.createIRI(copy.getResourceURI().toString()), DCTERMS.TITLE, null));
		assertFalse(copiedMetadata.contains(originalResource, null, null));
		assertEquals("carried over", ((StringResource) copy.getResource()).getString());
	}

	/**
	 * A reader that is already loading the members when a prune commits must not publish its copy afterwards:
	 * an authorization scan would then read a membership the store no longer holds. The reader and
	 * {@link ListImpl#invalidateChildren()} therefore have to contend for one monitor.
	 */
	@Test
	public void invalidateChildren_waitsForAReaderThatIsLoadingThePrePruneList() throws Exception {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry kept = duck.createLink(null, URI.create("https://slashdot.org/"), listEntry.getResourceURI());
		Entry pruned = duck.createLink(null, URI.create("https://digg.com/"), listEntry.getResourceURI());

		ListImpl list = spy((ListImpl) listEntry.getResource());
		list.invalidateChildren();
		CountDownLatch readerHoldsPrePruneGraph = new CountDownLatch(1);
		CountDownLatch pruneCommitted = new CountDownLatch(1);
		doAnswer(invocation -> {
			Model graph = (Model) invocation.callRealMethod();
			readerHoldsPrePruneGraph.countDown();
			if (!pruneCommitted.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("the loading reader was never released");
			}
			return graph;
		}).when(list).getGraph();

		ExecutorService reader = Executors.newSingleThreadExecutor();
		try {
			Future<java.util.List<URI>> readerView = reader.submit(() -> {
				pm.setAuthenticatedUserURI(donald);
				return list.getChildren();
			});
			assertTrue(readerHoldsPrePruneGraph.await(10, TimeUnit.SECONDS),
				"precondition: the reader must have loaded the graph as it was before the prune");

			// commit the prune the way a transaction on another thread does: through its own connection,
			// taking none of the monitors this class uses
			ValueFactory vf = rm.getRepository().getValueFactory();
			IRI listResource = vf.createIRI(listEntry.getResourceURI().toString());
			try (RepositoryConnection rc = rm.getRepository().getConnection()) {
				rc.remove(listResource, null, vf.createIRI(pruned.getEntryURI().toString()), listResource);
			}

			Thread invalidator = new Thread(list::invalidateChildren, "invalidate-children");
			invalidator.start();
			assertEquals(Thread.State.BLOCKED, awaitBlockedOrTerminated(invalidator),
				"invalidateChildren() must wait for the monitor the loading reader holds; on a different "
					+ "monitor it drops the members before the reader publishes them again");

			pruneCommitted.countDown();
			assertTrue(readerView.get(10, TimeUnit.SECONDS).contains(pruned.getEntryURI()),
				"precondition: the reader really did load the pre-prune members");
			invalidator.join(TimeUnit.SECONDS.toMillis(10));

			assertFalse(list.getChildren().contains(pruned.getEntryURI()),
				"a read after the invalidation must reflect the committed prune, not the reader's copy");
			assertTrue(list.getChildren().contains(kept.getEntryURI()), "the surviving member must remain");
		} finally {
			pruneCommitted.countDown();
			reader.shutdownNow();
		}
	}

	/**
	 * {@code setChildren} resolves its members before taking the monitor, since each costs a store read and the
	 * member count is client-controlled, but it diffs and validates only <em>under</em> the monitor it commits
	 * within. Relying on the outside diff, two concurrent writes to the same list diff the same
	 * pre-state, and the loser rewrites the member graph without calling {@code removeReferringList} for what the
	 * winner added — leaving a relation naming a list that no longer contains the entry, which then blocks
	 * re-adding it anywhere else. Asserted on that leftover relation rather than on the number of validation
	 * calls, which a diff hoisted back above the monitor would keep satisfying.
	 */
	@Test
	public void setChildrenReDiffsUnderTheRepositoryMonitor() throws Exception {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);

		ListImpl list = spy((ListImpl) listEntry.getResource());
		CountDownLatch writerIsDiffing = new CountDownLatch(1);
		CountDownLatch releaseWriter = new CountDownLatch(1);
		CountDownLatch contenderHasResolved = new CountDownLatch(1);
		doAnswer(invocation -> {
			// validation runs only under the monitor, so holding the writer here holds the monitor
			if (!CONTENDER.equals(Thread.currentThread().getName())) {
				writerIsDiffing.countDown();
				if (!releaseWriter.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("the diffing writer was never released");
				}
			}
			return invocation.callRealMethod();
		}).when(list).validateAdditions(any(), anyBoolean());
		doAnswer(invocation -> {
			if (CONTENDER.equals(Thread.currentThread().getName())) {
				// the contender's own pre-monitor pass: from here its only remaining wait is the monitor
				contenderHasResolved.countDown();
			}
			return invocation.callRealMethod();
		}).when(list).resolveMembers(any());

		ExecutorService writer = Executors.newSingleThreadExecutor();
		try {
			Future<?> write = writer.submit(() -> {
				pm.setAuthenticatedUserURI(donald);
				list.setChildren(java.util.List.of(member.getEntryURI()));
			});
			assertTrue(writerIsDiffing.await(10, TimeUnit.SECONDS),
				"precondition: the writer is re-diffing under the monitor");

			// A second writer that emptied the list from the pre-state it saw before the first writer committed
			// would rewrite the member graph without removing the member's relation to this list.
			AtomicReference<Throwable> contenderFailure = new AtomicReference<>();
			Thread contender = new Thread(() -> {
				pm.setAuthenticatedUserURI(donald);
				list.setChildren(java.util.List.of());
			}, CONTENDER);
			contender.setUncaughtExceptionHandler((thread, failure) -> contenderFailure.set(failure));
			contender.start();
			assertTrue(contenderHasResolved.await(10, TimeUnit.SECONDS),
				"precondition: the contender took its pre-monitor diff while the list was still empty");

			assertEquals(Thread.State.BLOCKED, awaitBlockedOrTerminated(contender),
				"a second writer must not be able to take the repository monitor while setChildren is diffing; "
					+ "if it can, both diff the same pre-state and the loser drops the winner's member");

			releaseWriter.countDown();
			// Both writes must actually have happened: every assertion below is equally satisfied by a run in
			// which one of the two threads died, which is the scenario never happening rather than passing.
			write.get(10, TimeUnit.SECONDS);
			assertTrue(contender.join(Duration.ofSeconds(10)), "the second writer must finish");
			assertNull(contenderFailure.get(), "the second writer must not fail");

			assertFalse(list.getChildren().contains(member.getEntryURI()),
				"precondition: the second writer emptied the list after the first one had added the member");
			assertTrue(((EntryImpl) member).getReferringListsInSameContext().isEmpty(),
				"the second writer must re-diff against the committed membership and remove the relation it "
					+ "inherited; a relation naming a list that no longer holds the entry blocks re-adding it "
					+ "anywhere else");
		} finally {
			releaseWriter.countDown();
			writer.shutdownNow();
		}
	}

	/**
	 * {@code invalidateChildren()} must not land inside another writer's open transaction. If it does, a reader
	 * reloads the pre-commit membership into the field and nothing drops it afterwards, so the writer's change is
	 * invisible to every later read — and on a group's member list the authorization cache then re-publishes the
	 * stale membership as authoritative.
	 */
	@Test
	public void invalidateChildrenWaitsForAWriterHoldingTheRepositoryMonitor() throws Exception {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);

		ListImpl list = spy((ListImpl) listEntry.getResource());
		CountDownLatch writerIsInTheTransaction = new CountDownLatch(1);
		CountDownLatch releaseWriter = new CountDownLatch(1);
		doAnswer(invocation -> {
			writerIsInTheTransaction.countDown();
			if (!releaseWriter.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("the writer was never released");
			}
			return invocation.callRealMethod();
		}).when(list).saveChildren(any(), any(RepositoryConnection.class));

		ExecutorService writer = Executors.newSingleThreadExecutor();
		try {
			writer.submit(() -> {
				pm.setAuthenticatedUserURI(donald);
				list.setChildren(java.util.List.of(member.getEntryURI()));
			});
			assertTrue(writerIsInTheTransaction.await(10, TimeUnit.SECONDS),
				"precondition: the writer is inside its open transaction");

			Thread invalidator = new Thread(list::invalidateChildren, "invalidate-children");
			invalidator.start();

			assertEquals(Thread.State.BLOCKED, awaitBlockedOrTerminated(invalidator),
				"invalidateChildren() must wait for a writer holding the repository monitor; landing inside an "
					+ "open transaction lets a reader republish the pre-commit membership with nothing to drop it");

			releaseWriter.countDown();
			invalidator.join(TimeUnit.SECONDS.toMillis(10));
			assertTrue(list.getChildren().contains(member.getEntryURI()), "the write itself must still land");
		} finally {
			releaseWriter.countDown();
			writer.shutdownNow();
		}
	}

	/**
	 * An {@code addChild} that waited for the repository monitor while another writer replaced the members must
	 * append to what that writer committed; working from its pre-monitor snapshot it writes a second
	 * {@code rdf:_4} and appends to a vector nothing reads any more.
	 */
	@Test
	public void addChildUsesTheMembersCommittedWhileItWaitedForTheMonitor() throws Exception {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		java.util.List<URI> members = new ArrayList<>();
		for (String host : java.util.List.of("a", "b", "c", "d", "e")) {
			members.add(duck.createLink(null, URI.create("https://" + host + ".example/"), null).getEntryURI());
		}
		URI added = duck.createLink(null, URI.create("https://x.example/"), null).getEntryURI();
		ListImpl list = (ListImpl) listEntry.getResource();
		list.setChildren(members.subList(0, 3));

		ExecutorService adder = Executors.newSingleThreadExecutor();
		try {
			CountDownLatch adderStarted = new CountDownLatch(1);
			AtomicReference<Thread> adderThread = new AtomicReference<>();
			Future<?> addition;
			synchronized (((EntryImpl) listEntry).repository) {
				addition = adder.submit(() -> {
					adderThread.set(Thread.currentThread());
					adderStarted.countDown();
					pm.setAuthenticatedUserURI(donald);
					list.addChild(added);
				});
				assertTrue(adderStarted.await(10, TimeUnit.SECONDS), "precondition: the adder must have started");
				assertEquals(Thread.State.BLOCKED, awaitBlockedOrTerminated(adderThread.get()),
					"precondition: the adder must wait for the repository monitor");
				list.setChildren(members);
			}
			addition.get(10, TimeUnit.SECONDS);

			list.invalidateChildren();
			java.util.List<URI> expected = new ArrayList<>(members);
			expected.add(added);
			assertEquals(expected, list.getChildren(),
				"the addition must follow the members committed while it waited, with no duplicate or gap");
		} finally {
			adder.shutdownNow();
		}
	}

	@Test
	public void getChildrenReturnsASnapshotNotAView() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null);
		URI first = duck.createLink(null, URI.create("https://slashdot.org/"), null).getEntryURI();
		URI second = duck.createLink(null, URI.create("https://digg.com/"), null).getEntryURI();
		List list = (List) listEntry.getResource();
		list.addChild(first);

		java.util.List<URI> before = list.getChildren();
		list.addChild(second);

		assertEquals(java.util.List.of(first), before, "a returned member list must not change under its caller");
	}

	@Test
	public void getChildrenKeepsTheNullMemberOfAGappedSequence() throws Exception {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null);
		URI first = duck.createLink(null, URI.create("https://slashdot.org/"), null).getEntryURI();
		URI third = duck.createLink(null, URI.create("https://digg.com/"), null).getEntryURI();

		ValueFactory vf = rm.getRepository().getValueFactory();
		IRI listResource = vf.createIRI(listEntry.getResourceURI().toString());
		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			rc.add(listResource, vf.createIRI(RDF.NAMESPACE + "_1"), vf.createIRI(first.toString()), listResource);
			rc.add(listResource, vf.createIRI(RDF.NAMESPACE + "_3"), vf.createIRI(third.toString()), listResource);
		}
		ListImpl list = (ListImpl) listEntry.getResource();
		list.invalidateChildren();

		assertEquals(Arrays.asList(first, null, third), list.getChildren());
	}

	@Test
	public void moveChildAfterReordersAndPersists() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null);
		URI a = duck.createLink(null, URI.create("https://a.example/"), null).getEntryURI();
		URI b = duck.createLink(null, URI.create("https://b.example/"), null).getEntryURI();
		URI c = duck.createLink(null, URI.create("https://c.example/"), null).getEntryURI();
		List list = (List) listEntry.getResource();
		list.setChildren(java.util.List.of(a, b, c));

		list.moveChildAfter(a, b);

		assertEquals(java.util.List.of(b, a, c), list.getChildren());
		((ContextImpl) duck).softCache.remove(listEntry);
		List reloaded = (List) duck.getByEntryURI(listEntry.getEntryURI()).getResource();
		assertEquals(java.util.List.of(b, a, c), reloaded.getChildren(), "the new order must be persisted");
	}

	/**
	 * The diff is validated before the monitor is taken, then recomputed under it. Anything the recomputation
	 * surfaces that the first pass never saw must still be validated, or a concurrent change lets an addition
	 * through that the rules reject — here a list that acquired a parent in the meantime.
	 */
	@Test
	public void setChildrenValidatesWhatOnlyTheReDiffUnderTheMonitorSurfaces() throws Exception {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry otherListEntry = duck.createResource(null, GraphType.List, null, null);
		Entry childList = duck.createResource(null, GraphType.List, null, null);
		ListImpl list = (ListImpl) listEntry.getResource();
		list.setChildren(java.util.List.of(childList.getEntryURI()));

		ListImpl spied = spy(list);
		CountDownLatch validatedOutside = new CountDownLatch(1);
		CountDownLatch releaseWriter = new CountDownLatch(1);
		AtomicInteger resolutions = new AtomicInteger();
		doAnswer(invocation -> {
			// the last step before the monitor is taken; hold the writer here on its first pass only
			if (resolutions.incrementAndGet() == 1) {
				validatedOutside.countDown();
				if (!releaseWriter.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("the writer was never released");
				}
			}
			return invocation.callRealMethod();
		}).when(spied).resolveMembers(any());

		ExecutorService writer = Executors.newSingleThreadExecutor();
		try {
			// re-submitting the membership it already has, so the first pass sees nothing to add
			Future<?> rewrite = writer.submit(() -> {
				pm.setAuthenticatedUserURI(donald);
				spied.setChildren(java.util.List.of(childList.getEntryURI()));
			});
			assertTrue(validatedOutside.await(10, TimeUnit.SECONDS), "precondition: the first pass has run");

			// through the spy: it carries its own copy of the field, so mutating the original would not reach the re-diff
			spied.setChildren(java.util.List.of());
			((List) otherListEntry.getResource()).addChild(childList.getEntryURI());
			releaseWriter.countDown();

			ExecutionException thrown = assertThrows(ExecutionException.class, () -> rewrite.get(10, TimeUnit.SECONDS));
			assertInstanceOf(RepositoryException.class, thrown.getCause(),
				"the re-diff surfaced an addition the first pass never validated, so it must be validated now");
			assertTrue(thrown.getCause().getMessage().contains("already have a parent"), thrown.getCause().getMessage());
		} finally {
			releaseWriter.countDown();
			writer.shutdownNow();
		}
	}

	/**
	 * {@code addChild} decides the single-parent rule under the monitor it commits under, for the same reason
	 * {@code setChildren} does: the rule reads the child's referring lists, which the other writer's commit
	 * changes, so two adds of the same parentless child list that both decided before either committed would
	 * each pass and leave the child with two parents — the state the rule exists to prevent, and one that then
	 * blocks moving the child anywhere.
	 */
	@Test
	public void addChildDecidesTheSingleParentRuleUnderTheRepositoryMonitor() throws Exception {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry firstParent = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry secondParent = duck.createResource(null, GraphType.List, null, null);
		Entry childList = duck.createResource(null, GraphType.List, null, null);

		ListImpl first = spy((ListImpl) firstParent.getResource());
		CountDownLatch firstIsInsideTheMonitor = new CountDownLatch(1);
		CountDownLatch releaseFirst = new CountDownLatch(1);
		doAnswer(invocation -> {
			firstIsInsideTheMonitor.countDown();
			if (!releaseFirst.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("the first writer was never released");
			}
			return invocation.callRealMethod();
		}).when(first).validateAddition(any(), any(), anyBoolean(), anyBoolean());

		ExecutorService writers = Executors.newSingleThreadExecutor();
		try {
			Future<?> firstAdd = writers.submit(() -> {
				pm.setAuthenticatedUserURI(donald);
				first.addChild(childList.getEntryURI());
			});
			assertTrue(firstIsInsideTheMonitor.await(10, TimeUnit.SECONDS),
				"precondition: the first writer holds the monitor and has not committed");

			AtomicReference<Throwable> secondFailure = new AtomicReference<>();
			Thread secondAdd = new Thread(() -> {
				pm.setAuthenticatedUserURI(donald);
				((List) secondParent.getResource()).addChild(childList.getEntryURI());
			}, "second-adder");
			secondAdd.setUncaughtExceptionHandler((thread, failure) -> secondFailure.set(failure));
			secondAdd.start();
			// Without this the second add could run entirely after the first committed, which every assertion
			// below would satisfy even if the rule were decided before the monitor.
			assertEquals(Thread.State.BLOCKED, awaitBlockedOrTerminated(secondAdd),
				"precondition: the second add is waiting on the monitor, not deciding after the first committed");

			releaseFirst.countDown();
			firstAdd.get(10, TimeUnit.SECONDS);
			assertTrue(secondAdd.join(Duration.ofSeconds(10)), "the second add must finish");

			Throwable refused = secondFailure.get();
			assertInstanceOf(RepositoryException.class, refused,
				"the second add must not decide its rule until the first has committed, so it must refuse");
			assertTrue(refused.getMessage().contains("already have another parent"), refused.getMessage());
			assertEquals(1, ((EntryImpl) childList).getReferringListsInSameContext().size(),
				"the child must end up in exactly one list");
		} finally {
			releaseFirst.countDown();
			writers.shutdownNow();
		}
	}

	/**
	 * A move names two members, and the removal happens before the insertion, so an unknown anchor must be
	 * refused rather than acted on: {@code moveChildBefore} would otherwise drop the child from the in-memory
	 * list behind an {@code ArrayIndexOutOfBoundsException}, and {@code moveChildAfter} would move it to the
	 * front and save that order.
	 */
	@Test
	public void movingRelativeToANonMemberIsRefusedAndLeavesTheListUnchanged() {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry first = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		Entry second = duck.createLink(null, URI.create("https://lwn.net/"), null);
		Entry stranger = duck.createLink(null, URI.create("https://example.com/"), null);
		List list = (List) listEntry.getResource();
		list.setChildren(java.util.List.of(first.getEntryURI(), second.getEntryURI()));

		assertThrows(RepositoryException.class,
			() -> list.moveChildBefore(first.getEntryURI(), stranger.getEntryURI()));
		assertThrows(RepositoryException.class,
			() -> list.moveChildAfter(first.getEntryURI(), stranger.getEntryURI()));

		assertEquals(java.util.List.of(first.getEntryURI(), second.getEntryURI()), list.getChildren(),
			"a refused move must leave the membership and its order untouched");
	}

	/**
	 * The membership reaches the shared field only after the commit. Publishing it earlier is visible to every
	 * concurrent reader for the length of the transaction, and the recovery that would undo it is reached through
	 * {@code catch (Exception)} — so an {@code Error} thrown inside the transaction strands the uncommitted
	 * membership in memory with no event to invalidate it. On a group's member list that is a phantom member the
	 * next authorization scan reads and caches as authoritative, for the life of the process.
	 */
	@Test
	public void anErrorDuringTheWriteLeavesNoUncommittedMembershipBehind() {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);

		ListImpl spied = spy((ListImpl) listEntry.getResource());
		doThrow(new StackOverflowError("simulated failure inside the transaction"))
			.when(spied).saveChildren(any(), any(RepositoryConnection.class));

		assertThrows(StackOverflowError.class,
			() -> spied.setChildren(java.util.List.of(member.getEntryURI())));

		assertTrue(spied.getChildren().isEmpty(),
			"an Error inside the transaction must leave the membership as the store still holds it");
		spied.invalidateChildren();
		assertTrue(spied.getChildren().isEmpty(), "and the store must not hold the membership either");
	}

	/**
	 * Moving a member relative to itself passes the membership guard, and the removal that precedes the insertion
	 * then leaves no anchor to find. Without a guard the failed insertion escaped before the restore and left the
	 * child gone from the in-memory list while the store still held it — on a group, a member silently revoked
	 * until restart. A self-move is a no-op instead.
	 */
	@Test
	public void movingAMemberRelativeToItselfLeavesTheListUnchanged() {
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		pm.setAuthenticatedUserURI(donald);
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry first = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		Entry second = duck.createLink(null, URI.create("https://lwn.net/"), null);
		List list = (List) listEntry.getResource();
		list.setChildren(java.util.List.of(first.getEntryURI(), second.getEntryURI()));

		list.moveChildBefore(first.getEntryURI(), first.getEntryURI());
		list.moveChildAfter(second.getEntryURI(), second.getEntryURI());

		assertEquals(java.util.List.of(first.getEntryURI(), second.getEntryURI()), list.getChildren(),
			"a self-move must keep every member and the order");
	}

	/**
	 * A removal reaches the shared field only after the commit. Removing from the live vector before the
	 * transaction leaves the member gone from memory while the store still holds it — on a group, isMember
	 * answers false until restart.
	 */
	@Test
	public void aFailedRemovalKeepsTheMemberTheStoreStillHolds() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		((List) listEntry.getResource()).addChild(member.getEntryURI());
		ListImpl spied = spy((ListImpl) listEntry.getResource());
		doThrow(new IllegalStateException("simulated write failure"))
			.when(spied).saveChildren(any(), any(RepositoryConnection.class));

		assertFalse(spied.removeChild(member.getEntryURI()));

		assertEquals(java.util.List.of(member.getEntryURI()), spied.getChildren(),
			"a failed removal must leave the member the store still holds");
	}

	/** Same as the removal above for an {@code Error}, which skips the {@code catch (Exception)} recovery. */
	@Test
	public void anErrorDuringARemovalKeepsTheMemberTheStoreStillHolds() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		((List) listEntry.getResource()).addChild(member.getEntryURI());
		ListImpl spied = spy((ListImpl) listEntry.getResource());
		doThrow(new StackOverflowError("simulated failure inside the transaction"))
			.when(spied).saveChildren(any(), any(RepositoryConnection.class));

		assertThrows(StackOverflowError.class, () -> spied.removeChild(member.getEntryURI()));

		assertEquals(java.util.List.of(member.getEntryURI()), spied.getChildren(),
			"an Error inside the removal must leave the member the store still holds");
	}

	@Test
	public void aFailedSetChildrenLeavesTheMembershipAndReportsTheCause() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		ListImpl spied = spy((ListImpl) listEntry.getResource());
		IllegalStateException writeFailure = new IllegalStateException("simulated write failure");
		doThrow(writeFailure).when(spied).saveChildren(any(), any(RepositoryConnection.class));

		RepositoryException thrown = assertThrows(RepositoryException.class,
			() -> spied.setChildren(java.util.List.of(member.getEntryURI())));

		assertSame(writeFailure, thrown.getCause(), "the write failure must be reported as the cause");
		assertTrue(spied.getChildren().isEmpty(), "a failed write must leave the published membership untouched");
		spied.invalidateChildren();
		assertTrue(spied.getChildren().isEmpty(), "and the store must not hold the membership either");
	}

	/**
	 * A listener that throws after the commit must not turn a committed write into a reported failure: a caller
	 * that empties a list and then removes its children would otherwise abandon them.
	 */
	@Test
	public void setChildrenReturnsWhenAListenerFailsAfterTheCommit() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		List list = (List) listEntry.getResource();
		RepositoryListener failing = new RepositoryListener() {
			@Override
			public void repositoryUpdated(RepositoryEventObject eventObject) {
				throw new IllegalStateException("simulated listener failure");
			}
		};
		rm.registerListener(failing, RepositoryEvent.ResourceUpdated);

		try {
			assertTrue(list.setChildren(java.util.List.of(member.getEntryURI())));
		} finally {
			rm.unregisterListener(failing, RepositoryEvent.ResourceUpdated);
		}

		assertEquals(java.util.List.of(member.getEntryURI()), reload(duck, listEntry).getChildren(),
			"the committed membership must stand");
	}

	@Test
	public void setChildrenStandsWhenClosingFailsAfterTheCommit() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		ListImpl spied = closeFailingSpy(listEntry);

		assertTrue(spied.setChildren(java.util.List.of(member.getEntryURI())));

		assertEquals(java.util.List.of(member.getEntryURI()), spied.getChildren());
		assertEquals(java.util.List.of(member.getEntryURI()), reload(duck, listEntry).getChildren(),
			"a close failure after the commit must not undo the write");
	}

	@Test
	public void moveChildStandsWhenClosingFailsAfterTheCommit() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		URI a = duck.createLink(null, URI.create("https://a.example/"), null).getEntryURI();
		URI b = duck.createLink(null, URI.create("https://b.example/"), null).getEntryURI();
		((List) listEntry.getResource()).setChildren(java.util.List.of(a, b));
		ListImpl spied = closeFailingSpy(listEntry);

		spied.moveChildAfter(a, b);

		assertEquals(java.util.List.of(b, a), spied.getChildren(), "the published order must be the committed one");
		assertEquals(java.util.List.of(b, a), reload(duck, listEntry).getChildren(),
			"a close failure after the commit must not undo the reorder");
	}

	@Test
	public void removeChildStandsWhenClosingFailsAfterTheCommit() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		((List) listEntry.getResource()).addChild(member.getEntryURI());
		ListImpl spied = closeFailingSpy(listEntry);

		assertTrue(spied.removeChild(member.getEntryURI()));

		assertTrue(spied.getChildren().isEmpty());
		assertTrue(reload(duck, listEntry).getChildren().isEmpty(), "a close failure after the commit must not undo the removal");
	}

	@Test
	public void addChildStandsWhenClosingFailsAfterTheCommit() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		ListImpl spied = closeFailingSpy(listEntry);

		spied.addChild(member.getEntryURI());

		assertEquals(java.util.List.of(member.getEntryURI()), spied.getChildren());
		assertEquals(java.util.List.of(member.getEntryURI()), reload(duck, listEntry).getChildren(),
			"a close failure after the commit must not undo the addition");
	}

	@Test
	public void setChildrenRefusesAChildWhoseEntryIsGone() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		URI gone = duck.createLink(null, URI.create("https://slashdot.org/"), null).getEntryURI();
		duck.remove(gone);
		List list = (List) listEntry.getResource();

		RepositoryException thrown = assertThrows(RepositoryException.class,
			() -> list.setChildren(java.util.List.of(gone)));

		assertTrue(thrown.getMessage().contains("does not exist"), thrown.getMessage());
		assertTrue(list.getChildren().isEmpty());
	}

	/** ENTRYSTORE-1112. A mouse entry held by the repository-wide SoftCache is still not an entry of duck. */
	@Test
	public void setChildrenRefusesAChildOfAnotherContext() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Context mouse = cm.getContext("mouse"); // Donald writes it as one of friendsOfMickey
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry foreign = mouse.createLink(null, URI.create("https://slashdot.org/"), null);
		List list = (List) listEntry.getResource();

		RepositoryException thrown = assertThrows(RepositoryException.class,
			() -> list.setChildren(java.util.List.of(foreign.getEntryURI())));

		assertTrue(thrown.getMessage().contains("does not exist"), thrown.getMessage());
		assertTrue(list.getChildren().isEmpty());
		assertTrue(foreign.getReferringListsInSameContext().isEmpty());
	}

	/**
	 * ENTRYSTORE-1112. A duck list naming a mouse entry, as the cross-context bug could leave behind, is removed
	 * recursively without removing the mouse entry: Administer on duck says nothing about mouse.
	 */
	@Test
	public void removeTreeLeavesAChildOfAnotherContextAlone() throws Exception {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Context mouse = cm.getContext("mouse"); // Donald writes it as one of friendsOfMickey
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry foreign = mouse.createLink(null, URI.create("https://slashdot.org/"), null);
		ListImpl list = withPlantedMember(listEntry, foreign.getEntryURI());

		list.removeTree();
		awaitTreeRemovals();

		assertNull(duck.getByEntryURI(listEntry.getEntryURI()));
		assertNotNull(mouse.getByEntryURI(foreign.getEntryURI()));
	}

	/** ENTRYSTORE-1112. Removing a list skips a member that is not an entry of its context instead of failing. */
	@Test
	public void removingAListThatNamesAChildOfAnotherContextSucceeds() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Context mouse = cm.getContext("mouse"); // Donald writes it as one of friendsOfMickey
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry foreign = mouse.createLink(null, URI.create("https://slashdot.org/"), null);
		withPlantedMember(listEntry, foreign.getEntryURI());

		duck.remove(listEntry.getEntryURI());

		assertNull(duck.getByEntryURI(listEntry.getEntryURI()));
		assertNotNull(mouse.getByEntryURI(foreign.getEntryURI()));
	}

	/** ENTRYSTORE-1112. Removing a list skips a member whose entry graph is gone instead of failing. */
	@Test
	public void removingAListWhoseMemberIsGoneSucceeds() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry member = duck.createLink(null, URI.create("https://slashdot.org/"), listEntry.getResourceURI());
		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			rc.clear(((EntryImpl) member).getSesameEntryURI());
		}
		evictFromSoftCache(member);

		duck.remove(listEntry.getEntryURI());

		assertNull(duck.getByEntryURI(listEntry.getEntryURI()));
	}

	/** Writes {@code member} into the stored sequence of the list directly, past the membership checks. */
	private ListImpl withPlantedMember(Entry listEntry, URI member) {
		ValueFactory vf = rm.getRepository().getValueFactory();
		IRI listResource = vf.createIRI(listEntry.getResourceURI().toString());
		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			rc.add(listResource, vf.createIRI(RDF.NAMESPACE + "_1"), vf.createIRI(member.toString()), listResource);
		}
		ListImpl list = (ListImpl) listEntry.getResource();
		list.invalidateChildren();
		return list;
	}

	/**
	 * The moved member must itself be a member: otherwise the move would persist a non-member past the existence,
	 * single-parent and referring-list steps an addition goes through — on a group, adding a member.
	 */
	@Test
	public void movingANonMemberIsRefusedAndAddsNothing() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		Entry listEntry = duck.createResource(null, GraphType.List, null, null); // since owner
		Entry first = duck.createLink(null, URI.create("https://slashdot.org/"), null);
		Entry stranger = duck.createLink(null, URI.create("https://example.com/"), null);
		List list = (List) listEntry.getResource();
		list.setChildren(java.util.List.of(first.getEntryURI()));

		assertThrows(RepositoryException.class, () -> list.moveChildAfter(stranger.getEntryURI(), first.getEntryURI()));

		assertEquals(java.util.List.of(first.getEntryURI()), reload(duck, listEntry).getChildren(),
			"a refused move must not persist the non-member");
		assertTrue(((EntryImpl) stranger).getReferringListsInSameContext().isEmpty());
	}

	/** Reads the list back from the store, bypassing the cached instance. */
	private static List reload(Context context, Entry listEntry) {
		((ContextImpl) context).softCache.remove(listEntry);
		return (List) context.getByEntryURI(listEntry.getEntryURI()).getResource();
	}

	/** A spy whose member-list writes use a connection that closes and then reports a close failure. */
	private static ListImpl closeFailingSpy(Entry listEntry) {
		ListImpl spied = spy((ListImpl) listEntry.getResource());
		doAnswer(invocation -> failingOnClose(((EntryImpl) listEntry).repository.getConnection()))
			.when(spied).openConnection();
		return spied;
	}

	private static RepositoryConnection failingOnClose(RepositoryConnection real) {
		return (RepositoryConnection) Proxy.newProxyInstance(RepositoryConnection.class.getClassLoader(),
			new Class<?>[]{RepositoryConnection.class}, (proxy, method, args) -> {
				if (method.getName().equals("close") && method.getParameterCount() == 0) {
					real.close();
					throw new org.eclipse.rdf4j.repository.RepositoryException("simulated close failure");
				}
				try {
					return method.invoke(real, args);
				} catch (InvocationTargetException e) {
					throw e.getCause();
				}
			});
	}

	/** Waits until {@code thread} settles on a monitor or finishes, so a test can tell those two apart. */
	private static Thread.State awaitBlockedOrTerminated(Thread thread) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		Thread.State state = thread.getState();
		while (state != Thread.State.BLOCKED && state != Thread.State.TERMINATED && System.nanoTime() < deadline) {
			Thread.sleep(1);
			state = thread.getState();
		}
		return state;
	}

	@Test
	public void applyACLtoChildren_setsTheWholeAclOfAReferenceWithoutLocalMetadata() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI mickey = pm.getPrincipalEntry("Mickey").getResourceURI();
		Entry listEntry = duck.createResource(null, GraphType.List, null, null);
		listEntry.addAllowedPrincipalsFor(AccessProperty.Administer, mickey);
		listEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		listEntry.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, daisy);
		Entry reference = duck.createReference(null, URI.create("http://example.com/resource"),
				URI.create("http://example.com/metadata"), null);
		((List) listEntry.getResource()).addChild(reference.getEntryURI());
		// loaded from the store, a Reference created without an entry graph has no es:metadata
		evictFromSoftCache(reference);
		assertNull(duck.get(reference.getId()).getLocalMetadataURI());

		((List) listEntry.getResource()).applyACLtoChildren(false);

		evictFromSoftCache(reference);
		Entry reloaded = duck.get(reference.getId());
		assertEquals(Set.of(mickey), reloaded.getAllowedPrincipalsFor(AccessProperty.Administer));
		assertEquals(Set.of(daisy), reloaded.getAllowedPrincipalsFor(AccessProperty.ReadResource));
		assertEquals(Set.of(daisy), reloaded.getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
		assertEquals(Set.of(), reloaded.getAllowedPrincipalsFor(AccessProperty.WriteMetadata));
		assertEquals(Set.of(), reloaded.getAllowedPrincipalsFor(AccessProperty.WriteResource));
	}

	@Test
	public void applyACLtoChildren_firesOneEntryUpdatedPerChildThatSeesTheListAcl() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		Entry listEntry = duck.createResource(null, GraphType.List, null, null);
		listEntry.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, daisy);
		Entry child = duck.createLink(null, URI.create("http://example.com/child"), null);
		Entry subList = duck.createResource(null, GraphType.List, null, null);
		Entry grandchild = duck.createLink(null, URI.create("http://example.com/grandchild"), null);
		((List) listEntry.getResource()).addChild(child.getEntryURI());
		((List) listEntry.getResource()).addChild(subList.getEntryURI());
		((List) subList.getResource()).addChild(grandchild.getEntryURI());
		// warm caches, which an event fired before the cache update would show stale
		for (Entry entry : java.util.List.of(child, subList, grandchild)) {
			entry.getAllowedPrincipalsFor(AccessProperty.ReadMetadata);
		}

		var events = recordAclEvents(AccessProperty.ReadMetadata,
				() -> ((List) listEntry.getResource()).applyACLtoChildren(true));

		assertEquals(java.util.List.of(
				new AclEvent(child.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(daisy)),
				new AclEvent(subList.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(daisy)),
				new AclEvent(grandchild.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(daisy))), events);
	}

	@Test
	public void applyACLtoChildren_firesNothingForAChildThatAlreadyHasTheListAcl() {
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Donald").getResourceURI());
		Context duck = cm.getContext("duck");
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		Entry listEntry = duck.createResource(null, GraphType.List, null, null);
		listEntry.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, daisy);
		duck.createLink(null, URI.create("http://example.com/child"), listEntry.getResourceURI());

		var events = recordAclEvents(AccessProperty.ReadMetadata,
				() -> ((List) listEntry.getResource()).applyACLtoChildren(true));

		// created in the list, the child already carries the list's ACL
		assertEquals(java.util.List.of(), events);
	}
}
