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

package org.entrystore.impl;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.vocabulary.DCTERMS;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.entrystore.Context;
import org.entrystore.Data;
import org.entrystore.Entry;
import org.entrystore.EntryType;
import org.entrystore.GraphType;
import org.entrystore.List;
import org.entrystore.PrincipalManager.AccessProperty;
import org.entrystore.ResourceType;
import org.entrystore.exception.InvalidExternalMetadataURIException;
import org.entrystore.exception.SelfReferencingExternalMetadataException;
import org.entrystore.repository.RepositoryEvent;
import org.entrystore.repository.RepositoryEventObject;
import org.entrystore.repository.RepositoryException;
import org.entrystore.repository.RepositoryListener;
import org.entrystore.repository.config.Settings;
import org.entrystore.repository.util.ModelUtil;
import org.entrystore.repository.util.URISplit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.eclipse.rdf4j.model.util.Values.iri;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class EntryImplTest extends AbstractCoreTest {

	private Context context;

	private Entry listEntry;

	private Entry linkEntry;

	private Entry refEntry;

	private Entry refLinkEntry;

	private Entry resourceEntry;

	@BeforeEach
	public void setUp() {
		super.setUp();
		rm.setCheckForAuthorization(false);

		// A new Context
		Entry entry = cm.createResource(null, GraphType.Context, null, null);
		context = (Context) entry.getResource();
		listEntry = context.createResource(null, GraphType.List, null, null);
		linkEntry = context.createLink(null, URI.create("http://slashdot.org/"), null);
		refEntry = context.createReference(null, URI.create("http://reddit.com/"), URI.create("http://example.com/md1"), null);
		refLinkEntry = context.createLinkReference(null, URI.create("http://vk.se/"), URI.create("http://vk.se/md1"), null);
		resourceEntry = context.createResource(null, GraphType.None, ResourceType.InformationResource, null);
		File pomFile = new File("pom.xml");
		resourceEntry.setFilename(pomFile.getName());
		resourceEntry.setMimetype("text/xml");
	}

	@Test
	public void builtinType() {
		// Checking that built-in type cannot be changed for local resources
		try {
			listEntry.setGraphType(GraphType.None);
			fail("Successfully (and erroneously) changed the builtin type" + " of a local resource!");
		} catch (RepositoryException ignored) {
		}

		// Checking that builtintype CAN be changed for links.
		assertSame(GraphType.None, linkEntry.getGraphType());
		linkEntry.setGraphType(GraphType.List);
		assertSame(GraphType.List, linkEntry.getGraphType());

		// Checking that builtintype CAN be changed for references.
		assertSame(GraphType.None, refEntry.getGraphType());
		refEntry.setGraphType(GraphType.List);
		assertSame(GraphType.List, refEntry.getGraphType());
	}

	/**
	 * ENTRYSTORE-1074 lets a MetadataImpl skip clearing a metadata graph it believes it left empty.
	 * That belief only covers writes that went through the MetadataImpl itself, so deletion must not
	 * act on it: whatever else put statements there — a restore, a repair, a direct store write —
	 * still has to go, and a skipped clear leaves it orphaned behind an entry that no longer exists.
	 */
	@Test
	public void remove_clearsAMetadataGraphWrittenBehindTheEntrysBack() {
		EntryImpl entry = (EntryImpl) context.createLink(null, URI.create("http://example.com/behind-the-back"), null);
		IRI metadataIRI = entry.getSesameLocalMetadataURI();

		// Written straight to the store so the entry's own MetadataImpl still holds the knownEmpty
		// hint it was created with; going through setGraph would clear the hint and prove nothing.
		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			ValueFactory vf = rc.getValueFactory();
			rc.add(vf.createIRI(entry.getResourceURI().toString()),
					vf.createIRI("http://purl.org/dc/terms/title"), vf.createLiteral("behind the back"),
					metadataIRI);
		}

		context.remove(entry.getEntryURI());

		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			assertFalse(rc.hasStatement(null, null, null, false, metadataIRI),
					"deleting an entry must clear its metadata graph, including statements its own "
							+ "MetadataImpl never wrote");
		}
	}

	@Test
	public void referenceType() {
		assertSame(EntryType.Local, listEntry.getEntryType());
		assertSame(EntryType.Link, linkEntry.getEntryType());
		assertSame(EntryType.Reference, refEntry.getEntryType());
	}

	@Test
	public void representationType() {
		assertSame(ResourceType.InformationResource, listEntry.getResourceType());
		// Checking that representationtype cannot be changed for local
		// resources
		try {
			listEntry.setResourceType(ResourceType.NamedResource);
			fail("Succesfully (and erronously) changed the representationtype" + " of a local resource!");
		} catch (RepositoryException ignored) {
		}

		assertSame(ResourceType.InformationResource, linkEntry.getResourceType());
		linkEntry.setResourceType(ResourceType.NamedResource);
		assertSame(ResourceType.NamedResource, linkEntry.getResourceType());

		assertSame(ResourceType.InformationResource, refEntry.getResourceType());
		refEntry.setResourceType(ResourceType.Unknown);
		assertSame(ResourceType.Unknown, refEntry.getResourceType());
	}

	@Test
	public void dates() {
		assertNotNull(listEntry.getCreationDate());
		assertNotNull(listEntry.getModifiedDate());
		listEntry.getLocalMetadata().setGraph(listEntry.getLocalMetadata().getGraph()); // pretend
		// to
		// change
		// the
		// metadata
		// graph.
		assertNotNull(listEntry.getModifiedDate());
	}


//	@Test
//	public void rdf() {
//		Graph mmdGraph = listEntry.getGraph();
//		assertTrue(mmdGraph.size() == 6);
//		assertTrue(mmdGraph.match(null, RepositoryProperties.resource, null).hasNext());
//		assertTrue(mmdGraph.match(null, RepositoryProperties.metadata, null).hasNext());
//		assertTrue(mmdGraph.match(null, RepositoryProperties.Created, null).hasNext());
//		assertTrue(mmdGraph.match(null, RDF.TYPE, null).hasNext());
//
//		assertTrue(refEntry.getExternalMetadataCacheDate() == null);
//		refEntry.getCachedExternalMetadata().setGraph(new GraphImpl());
//		assertTrue(refEntry.getExternalMetadataCacheDate() != null);
//
//		assertTrue(refLinkEntry.getExternalMetadataCacheDate() == null);
//		refLinkEntry.getCachedExternalMetadata().setGraph(new GraphImpl());
//		assertTrue(refLinkEntry.getExternalMetadataCacheDate() != null);
//
//	}

	@Test
	public void rdf() {
		Model mmdGraph = listEntry.getGraph();
//		assertTrue(mmdGraph.size() == 6);
		assertFalse(mmdGraph.filter(null, RepositoryProperties.resource, null).isEmpty());
		assertFalse(mmdGraph.filter(null, RepositoryProperties.metadata, null).isEmpty());
		assertFalse(mmdGraph.filter(null, RepositoryProperties.Created, null).isEmpty());
		assertFalse(mmdGraph.filter(null, RDF.TYPE, null).isEmpty());

		assertNull(refEntry.getExternalMetadataCacheDate());
		refEntry.getCachedExternalMetadata().setGraph(new LinkedHashModel());
		assertNotNull(refEntry.getExternalMetadataCacheDate());

		assertNull(refLinkEntry.getExternalMetadataCacheDate());
		refLinkEntry.getCachedExternalMetadata().setGraph(new LinkedHashModel());
		assertNotNull(refLinkEntry.getExternalMetadataCacheDate());

	}

	@Test
	public void setEntryGraph() {
		Model mmdGraph = listEntry.getGraph();
		listEntry.setGraph(mmdGraph);
		Model mmdGraph2 = listEntry.getGraph();
		assertEquals(mmdGraph.size(), mmdGraph2.size());
	}

	@Test
	public void refLocalEntry() {
		Entry ref = context.createReference(null, linkEntry.getResourceURI(), linkEntry.getLocalMetadataURI(), null);
		assertEquals(ref.getCachedExternalMetadata().getGraph().size(), linkEntry.getLocalMetadata().getGraph().size());
	}

	@Test
	public void createLinkReferenceRejectsItsOwnMetadataAsExternalMetadata() {
		URI ownMetadataURI = URISplit.createURI(rm.getRepositoryURL().toString(), context.getEntry().getId(),
				RepositoryProperties.MD_PATH, "selfReference");

		assertThrows(SelfReferencingExternalMetadataException.class,
				() -> context.createLinkReference("selfReference", URI.create("http://vk.se/"), ownMetadataURI, null));
		assertNull(context.get("selfReference"));
	}

	@Test
	public void createReferenceRejectsItsOwnMetadataAsExternalMetadata() {
		URI ownMetadataURI = URISplit.createURI(rm.getRepositoryURL().toString(), context.getEntry().getId(),
				RepositoryProperties.MD_PATH, "selfReference");

		assertThrows(SelfReferencingExternalMetadataException.class,
				() -> context.createReference("selfReference", URI.create("http://vk.se/"), ownMetadataURI, null));
		assertNull(context.get("selfReference"));
	}

	/**
	 * All URIs of an entry resolve to the entry, and each of them caused unbounded recursion when loading the entry.
	 */
	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {RepositoryProperties.MD_PATH, RepositoryProperties.ENTRY_PATH,
			RepositoryProperties.DATA_PATH, RepositoryProperties.EXTERNAL_MD_PATH})
	public void setExternalMetadataURIRejectsAnUriOfTheEntryItself(String path) {
		URI ownURI = URISplit.createURI(rm.getRepositoryURL().toString(), context.getEntry().getId(), path,
				refLinkEntry.getId());

		assertThrows(SelfReferencingExternalMetadataException.class, () -> refLinkEntry.setExternalMetadataURI(ownURI));

		assertEquals(URI.create("http://vk.se/md1"), refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void setGraphRejectsOwnMetadataAsExternalMetadataBeforeChangingTheEntry() {
		ValueFactory vf = rm.getValueFactory();
		IRI entryIRI = vf.createIRI(refLinkEntry.getEntryURI().toString());
		Model graph = refLinkEntry.getGraph();
		graph.remove(entryIRI, RepositoryProperties.resource, null);
		graph.add(entryIRI, RepositoryProperties.resource, vf.createIRI("http://vk.se/changed"));
		graph.remove(entryIRI, RepositoryProperties.externalMetadata, null);
		IRI ownMetadataIRI = vf.createIRI(refLinkEntry.getLocalMetadataURI().toString());
		graph.add(entryIRI, RepositoryProperties.externalMetadata, ownMetadataIRI);

		assertThrows(SelfReferencingExternalMetadataException.class, () -> refLinkEntry.setGraph(graph));

		assertEquals(URI.create("http://vk.se/"), refLinkEntry.getResourceURI());
		assertEquals(URI.create("http://vk.se/md1"), refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void setGraphAcceptsTheUnchangedExternalMetadataOfAnEntryThatRefersToItself() {
		ValueFactory vf = rm.getValueFactory();
		IRI entryIRI = vf.createIRI(refLinkEntry.getEntryURI().toString());
		// Such entries were created before the self-reference check, so the self-reference is written to the store
		replaceExternalMetadataInStore(refLinkEntry, refLinkEntry.getLocalMetadataURI());
		((ContextImpl) context).softCache.remove(refLinkEntry);
		Entry legacyEntry = context.get(refLinkEntry.getId());
		Model graph = legacyEntry.getGraph();
		graph.remove(entryIRI, RepositoryProperties.resource, null);
		graph.add(entryIRI, RepositoryProperties.resource, vf.createIRI("http://vk.se/changed"));

		legacyEntry.setGraph(graph);

		assertEquals(URI.create("http://vk.se/changed"), legacyEntry.getResourceURI());
		assertEquals(refLinkEntry.getLocalMetadataURI(), legacyEntry.getExternalMetadataURI());
	}

	@Test
	public void createLinkReferenceRejectsTheRepositoryBaseUrlAsExternalMetadata() {
		URI baseURI = URI.create(rm.getRepositoryURL().toString());

		assertThrows(InvalidExternalMetadataURIException.class,
				() -> context.createLinkReference("baseReference", URI.create("http://vk.se/"), baseURI, null));
		assertNull(context.get("baseReference"));
	}

	@Test
	public void setExternalMetadataURIRejectsAnUriInTheRepositoryThatDoesNotDenoteAnEntry() {
		URI entryPathWithoutId = URI.create(rm.getRepositoryURL() + context.getEntry().getId() + "/"
				+ RepositoryProperties.ENTRY_PATH);

		assertThrows(InvalidExternalMetadataURIException.class,
				() -> refLinkEntry.setExternalMetadataURI(entryPathWithoutId));

		assertEquals(URI.create("http://vk.se/md1"), refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void setGraphRejectsAnExternalMetadataUriInTheRepositoryThatDoesNotDenoteAnEntry() {
		ValueFactory vf = rm.getValueFactory();
		IRI entryIRI = vf.createIRI(refLinkEntry.getEntryURI().toString());
		Model graph = refLinkEntry.getGraph();
		graph.remove(entryIRI, RepositoryProperties.resource, null);
		graph.add(entryIRI, RepositoryProperties.resource, vf.createIRI("http://vk.se/changed"));
		graph.remove(entryIRI, RepositoryProperties.externalMetadata, null);
		graph.add(entryIRI, RepositoryProperties.externalMetadata, vf.createIRI(rm.getRepositoryURL().toString()));

		assertThrows(InvalidExternalMetadataURIException.class, () -> refLinkEntry.setGraph(graph));

		assertEquals(URI.create("http://vk.se/"), refLinkEntry.getResourceURI());
		assertEquals(URI.create("http://vk.se/md1"), refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void createLinkReferenceAcceptsTheRepositoryBaseUrlFollowedByQueryParametersAsExternalMetadata() {
		// Accepted in 5.x as well; such a URI does not denote an entry and yields an empty graph
		URI searchURI = URI.create(rm.getRepositoryURL() + "search?type=solr&query=title:x");

		Entry reference = context.createLinkReference("searchReference", URI.create("http://vk.se/"), searchURI, null);

		assertEquals(searchURI, reference.getExternalMetadataURI());
		assertTrue(reference.getCachedExternalMetadata().getGraph().isEmpty());
	}

	@Test
	public void setExternalMetadataURIAcceptsTheRepositoryBaseUrlFollowedByQueryParameters() {
		URI searchURI = URI.create(rm.getRepositoryURL() + "search?type=solr&query=title:x");

		refLinkEntry.setExternalMetadataURI(searchURI);

		assertEquals(searchURI, refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void setExternalMetadataURIAcceptsTheMetadataOfAnotherSystem() {
		URI otherSystemMetadataURI = URI.create("http://example.org/metadata/42");

		refLinkEntry.setExternalMetadataURI(otherSystemMetadataURI);

		assertEquals(otherSystemMetadataURI, refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void setExternalMetadataURIAcceptsTheMetadataOfAnotherEntry() {
		refLinkEntry.setExternalMetadataURI(linkEntry.getLocalMetadataURI());

		assertEquals(linkEntry.getLocalMetadataURI(), refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void setExternalMetadataURIRejectsAnEntryWithoutExternalMetadataURI() {
		assertThrows(InvalidExternalMetadataURIException.class,
				() -> listEntry.setExternalMetadataURI(URI.create("http://example.org/metadata/42")));

		assertNull(listEntry.getExternalMetadataURI());
	}

	@Test
	public void setGraphRejectsExternalMetadataForALinkBeforeChangingTheEntry() {
		ValueFactory vf = rm.getValueFactory();
		IRI entryIRI = vf.createIRI(linkEntry.getEntryURI().toString());
		Model graph = linkEntry.getGraph();
		graph.remove(entryIRI, RepositoryProperties.resource, null);
		graph.add(entryIRI, RepositoryProperties.resource, vf.createIRI("http://slashdot.org/changed"));
		graph.add(entryIRI, RepositoryProperties.externalMetadata, vf.createIRI("http://example.org/metadata/42"));

		assertThrows(InvalidExternalMetadataURIException.class, () -> linkEntry.setGraph(graph));

		assertEquals(URI.create("http://slashdot.org/"), linkEntry.getResourceURI());
		assertNull(linkEntry.getExternalMetadataURI());
	}

	@Test
	public void setGraphChangesTheExternalMetadataOfALinkThatKeptItFromBeingALinkReference() {
		// Changing the entry type keeps the external metadata URI, and such an entry could change it in 5.x
		refLinkEntry.setEntryType(EntryType.Link);
		ValueFactory vf = rm.getValueFactory();
		IRI entryIRI = vf.createIRI(refLinkEntry.getEntryURI().toString());
		Model graph = refLinkEntry.getGraph();
		graph.remove(entryIRI, RepositoryProperties.externalMetadata, null);
		graph.add(entryIRI, RepositoryProperties.externalMetadata, vf.createIRI("http://vk.se/md2"));

		refLinkEntry.setGraph(graph);

		assertEquals(URI.create("http://vk.se/md2"), refLinkEntry.getExternalMetadataURI());
	}

	@Test
	public void setResourceURIOfAReferenceToALocalEntryLeavesTheMetadataOfTheReferencedEntryUnchanged() {
		ValueFactory vf = rm.getValueFactory();
		IRI linkResourceIRI = vf.createIRI(linkEntry.getResourceURI().toString());
		Model metadata = new LinkedHashModel();
		metadata.add(linkResourceIRI, DCTERMS.TITLE, vf.createLiteral("Slashdot"));
		linkEntry.getLocalMetadata().setGraph(metadata);
		Entry reference = context.createReference(null, linkEntry.getResourceURI(), linkEntry.getLocalMetadataURI(),
				null);

		reference.setResourceURI(URI.create("http://slashdot.org/changed"));

		assertEquals(URI.create("http://slashdot.org/changed"), reference.getResourceURI());
		Model referencedMetadata = linkEntry.getLocalMetadata().getGraph();
		assertEquals(1, referencedMetadata.size());
		assertTrue(referencedMetadata.contains(linkResourceIRI, DCTERMS.TITLE, vf.createLiteral("Slashdot")));
	}

	@Test
	public void equalsAndHashCode() {
		EntryImpl original = (EntryImpl) linkEntry;
		// a distinct instance for the same entry, as after a SoftCache eviction/miss
		EntryImpl duplicate = new EntryImpl(original.getId(), (ContextImpl) context, rm, original.getRepository());

		assertNotSame(original, duplicate);
		assertEquals(original, duplicate);
		assertEquals(original.hashCode(), duplicate.hashCode());

		Set<Entry> entries = new HashSet<>();
		entries.add(original);
		entries.add(duplicate);
		assertEquals(1, entries.size());

		assertNotEquals(listEntry, linkEntry);
		assertNotEquals(null, linkEntry);
		assertNotEquals("not an entry", linkEntry);
	}

	@Test
	public void equalsAndHashCodeOnUninitializedEntry() {
		// the package-private bootstrap constructor leaves entryURI null
		EntryImpl uninitialized = new EntryImpl(rm, ((EntryImpl) linkEntry).getRepository());

		// below needed bcos: with a null entryURI the field comparison can never match, so only the identity
		// short-circuit keeps equals reflexive
		assertEquals(uninitialized, uninitialized);
		assertNotEquals(uninitialized, linkEntry);
		assertNotEquals(linkEntry, uninitialized);
		assertEquals(0, uninitialized.hashCode());
	}

	@Test
	public void fileSizeSurvivesStoreReload() {
		long expectedSize = 4096L;
		resourceEntry.setFileSize(expectedSize);

		// Drop the in-memory cache and reload from the repository, as happens
		// after a SoftCache eviction. loadFromStatements resets fileSize to -1.
		((EntryImpl) resourceEntry).load();

		assertEquals(expectedSize, resourceEntry.getFileSize());
	}

	@Test
	public void zeroFileSizeSurvivesStoreReload() {
		// The guard pivots at 0: a stored size of 0 was returned as -1 by the old
		// `fileSize > 0` guard, so this pins the fix at the boundary it changes.
		resourceEntry.setFileSize(0L);

		((EntryImpl) resourceEntry).load();

		assertEquals(0L, resourceEntry.getFileSize());
	}

	@Test
	public void setGraph_keepsTheFileSizeWhenTheGraphOmitsIt() {
		resourceEntry.setFileSize(4096L);
		EntryImpl impl = (EntryImpl) resourceEntry;
		Model body = resourceEntry.getGraph();
		body.remove(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null);

		resourceEntry.setGraph(body);

		impl.load();
		assertEquals(4096L, resourceEntry.getFileSize());
	}

	@Test
	public void setGraph_keepsTheFileSizeWhenTheGraphChangesIt() {
		resourceEntry.setFileSize(4096L);
		EntryImpl impl = (EntryImpl) resourceEntry;
		Model body = resourceEntry.getGraph();
		body.remove(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null);
		body.add(impl.getSesameResourceURI(), RepositoryProperties.fileSize, rm.getValueFactory().createLiteral(1L));

		resourceEntry.setGraph(body);

		impl.load();
		assertEquals(4096L, resourceEntry.getFileSize());
		assertEquals(1,
				resourceEntry.getGraph().filter(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null).size());
	}

	@Test
	public void setGraph_keepsAFileSizeOfZero() {
		resourceEntry.setFileSize(0L);
		EntryImpl impl = (EntryImpl) resourceEntry;
		Model body = resourceEntry.getGraph();
		body.remove(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null);
		body.add(impl.getSesameResourceURI(), RepositoryProperties.fileSize, rm.getValueFactory().createLiteral(1L));

		resourceEntry.setGraph(body);

		impl.load();
		assertEquals(0L, resourceEntry.getFileSize());
		Model graph = resourceEntry.getGraph();
		assertEquals(1, graph.filter(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null).size());
	}

	// Only the size of the entry's own resource is protected.
	@Test
	public void setGraph_keepsAFileSizeOnAnotherSubject() {
		resourceEntry.setFileSize(4096L);
		EntryImpl impl = (EntryImpl) resourceEntry;
		ValueFactory vf = rm.getValueFactory();
		IRI otherFile = vf.createIRI("http://example.com/other-file");
		Model body = resourceEntry.getGraph();
		body.remove(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null);
		body.add(impl.getSesameResourceURI(), RepositoryProperties.fileSize, vf.createLiteral(1L));
		body.add(otherFile, RepositoryProperties.fileSize, vf.createLiteral(7L));

		resourceEntry.setGraph(body);

		impl.load();
		assertEquals(4096L, resourceEntry.getFileSize());
		Model graph = resourceEntry.getGraph();
		assertEquals(1, graph.filter(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null).size());
		assertTrue(graph.contains(otherFile, RepositoryProperties.fileSize, vf.createLiteral(7L)));
	}

	@Test
	public void setGraph_doesNotSetAFileSizeOnAnEntryWithoutOne() {
		EntryImpl impl = (EntryImpl) linkEntry;
		Model body = linkEntry.getGraph();
		body.add(impl.getSesameResourceURI(), RepositoryProperties.fileSize, rm.getValueFactory().createLiteral(4096L));

		linkEntry.setGraph(body);

		impl.load();
		assertEquals(-1L, linkEntry.getFileSize());
		assertFalse(linkEntry.getGraph().contains(impl.getSesameResourceURI(), RepositoryProperties.fileSize, null));
	}

	@Test
	public void setGraph_renamingTheResourceKeepsTheFileSize() {
		EntryImpl named = (EntryImpl) context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		named.setFileSize(4096L);
		IRI oldResourceIRI = named.getSesameResourceURI();
		IRI newResourceIRI = rm.getValueFactory().createIRI("http://example.com/concepts/sized");
		// what a client PUTs back: the GET body with only es:resource changed
		Model body = named.getGraph();
		body.remove(named.getSesameEntryURI(), RepositoryProperties.resource, oldResourceIRI);
		body.add(named.getSesameEntryURI(), RepositoryProperties.resource, newResourceIRI);
		body.remove(oldResourceIRI, RepositoryProperties.fileSize, null);

		named.setGraph(body);

		named.load();
		assertEquals(4096L, named.getFileSize());
		assertFalse(named.getGraph().contains(oldResourceIRI, RepositoryProperties.fileSize, null));
	}

	@Test
	public void setGraph_renamingTheResourceIgnoresASubmittedFileSize() {
		EntryImpl named = (EntryImpl) context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		named.setFileSize(4096L);
		ValueFactory vf = rm.getValueFactory();
		IRI oldResourceIRI = named.getSesameResourceURI();
		IRI newResourceIRI = vf.createIRI("http://example.com/concepts/resized");
		// the GET body with es:resource changed and another size, still on the old resource URI
		Model body = named.getGraph();
		body.remove(named.getSesameEntryURI(), RepositoryProperties.resource, oldResourceIRI);
		body.add(named.getSesameEntryURI(), RepositoryProperties.resource, newResourceIRI);
		body.remove(oldResourceIRI, RepositoryProperties.fileSize, null);
		body.add(oldResourceIRI, RepositoryProperties.fileSize, vf.createLiteral(1L));

		named.setGraph(body);

		named.load();
		assertEquals(4096L, named.getFileSize());
		Model graph = named.getGraph();
		assertEquals(Set.of(vf.createLiteral(4096L)),
				graph.filter(newResourceIRI, RepositoryProperties.fileSize, null).objects());
		assertFalse(graph.contains(oldResourceIRI, RepositoryProperties.fileSize, null));
	}

	@Test
	public void setGraph_renamingWithTheBodyEntrystoreJsSendsIgnoresASubmittedFileSize() {
		EntryImpl named = (EntryImpl) context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		named.setFileSize(4096L);
		ValueFactory vf = rm.getValueFactory();
		IRI oldResourceIRI = named.getSesameResourceURI();
		IRI newResourceIRI = vf.createIRI("http://example.com/concepts/resized-by-entrystore-js");
		// EntryInfo.setResourceURI moves the old URI's statements to the new subject; the size is changed on top
		Model body = ModelUtil.replaceSubject(named.getGraph(), oldResourceIRI, newResourceIRI);
		body.remove(named.getSesameEntryURI(), RepositoryProperties.resource, oldResourceIRI);
		body.add(named.getSesameEntryURI(), RepositoryProperties.resource, newResourceIRI);
		body.remove(newResourceIRI, RepositoryProperties.fileSize, null);
		body.add(newResourceIRI, RepositoryProperties.fileSize, vf.createLiteral(1L));

		named.setGraph(body);

		named.load();
		assertEquals(4096L, named.getFileSize());
		Model graph = named.getGraph();
		assertEquals(Set.of(vf.createLiteral(4096L)),
				graph.filter(newResourceIRI, RepositoryProperties.fileSize, null).objects());
		assertFalse(graph.contains(oldResourceIRI, RepositoryProperties.fileSize, null));
	}

	@Test
	public void fileSizeIsNegativeOneWhenNeverSet() {
		// An entry with no fileSize statement must report -1 after reload rather
		// than throwing on the absent statement.
		Entry unsizedEntry = context.createResource(null, GraphType.None, ResourceType.InformationResource, null);

		((EntryImpl) unsizedEntry).load();

		assertEquals(-1L, unsizedEntry.getFileSize());
	}

	@Test
	public void invRelCache() {
		EntryImpl sourceEntry = (EntryImpl) context.createResource(null, GraphType.None, null, null);
		EntryImpl targetEntry = (EntryImpl) context.createResource(null, GraphType.None, null, null);
		ValueFactory vf = sourceEntry.getRepository().getValueFactory();
		IRI pred = vf.createIRI("http://example.com/related");
		Statement stm = vf.createStatement(sourceEntry.getSesameResourceURI(), pred, targetEntry.getSesameResourceURI());
		EntryImpl guestE = (EntryImpl) pm.getGuestUser().getEntry();
		Statement readStm = vf.createStatement(sourceEntry.getSesameResourceURI(), RepositoryProperties.Read, guestE.getSesameResourceURI());
		Model g = sourceEntry.getGraph();

		//No relations in target entry
		assertTrue(targetEntry.getRelations().isEmpty());

		//Testing to create a relation to target entry
		g.add(stm);
		sourceEntry.setGraph(g);
		assertFalse(targetEntry.getRelations().isEmpty());

		//Testing to manually remove relation to target entry
		g.remove(stm);
		sourceEntry.setGraph(g);
		assertTrue(targetEntry.getRelations().isEmpty());

		//Testing to change acl and making sure that principal inv-rel-cache (relations) is not affected.
		int rels = guestE.getRelations().size();
		g.add(readStm);
		sourceEntry.setGraph(g);
		assertEquals(guestE.getRelations().size(), rels);

		//Testing that inv-rel-cache of target entry is updated upon remove of source entry.
		g.add(stm);
		sourceEntry.setGraph(g);
		assertFalse(targetEntry.getRelations().isEmpty());
		context.remove(sourceEntry.getEntryURI());
		assertTrue(targetEntry.getRelations().isEmpty());
	}

	private static Stream<Arguments> unrenamableLocalEntries() {
		return Stream.of(
			local("list", "local entry of graph type List", t -> t.listEntry),
			local("graph", "local entry of graph type Graph",
				t -> t.context.createResource(null, GraphType.Graph, null, null)),
			local("string", "local entry of graph type String",
				t -> t.context.createResource(null, GraphType.String, null, null)),
			local("context", "of a Context", t -> t.context.getEntry()),
			local("user", "of a User", t -> t.pm.getPrincipalEntry("Daisy")),
			local("group", "of a Group", t -> t.pm.createResource(null, GraphType.Group, null, null)));
	}

	private static Arguments local(String kind, String messagePart, Function<EntryImplTest, Entry> pick) {
		return arguments(kind, messagePart, pick);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("unrenamableLocalEntries")
	public void setResourceURI_refusesALocalEntryOfABuiltinGraphType(String kind, String messagePart,
			Function<EntryImplTest, Entry> pick) {
		Entry entry = pick.apply(this);
		URI before = entry.getResourceURI();

		IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
				() -> entry.setResourceURI(URI.create(before + "-renamed")));

		assertTrue(thrown.getMessage().contains(messagePart), thrown.getMessage());
		assertEquals(before, entry.getResourceURI());
	}

	@Test
	public void setResourceURI_onALocalNamedEntryKeepsTypeAclMetadataAndIndex() {
		Entry named = context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		named.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		ValueFactory vf = rm.getValueFactory();
		URI oldResourceURI = named.getResourceURI();
		IRI oldResourceIRI = vf.createIRI(oldResourceURI.toString());
		Model metadata = new LinkedHashModel();
		metadata.add(oldResourceIRI, DCTERMS.TITLE, vf.createLiteral("kept across the rename"));
		named.getLocalMetadata().setGraph(metadata);
		URI newResourceURI = URI.create("http://example.com/concepts/renamed");

		named.setResourceURI(newResourceURI);

		assertEquals(newResourceURI, named.getResourceURI());
		assertEquals(EntryType.Local, named.getEntryType());
		assertEquals(GraphType.None, named.getGraphType());
		assertEquals(ResourceType.NamedResource, named.getResourceType());
		assertTrue(named.getAllowedPrincipalsFor(AccessProperty.ReadResource).contains(daisy));
		Model renamedMetadata = named.getLocalMetadata().getGraph();
		assertTrue(renamedMetadata.contains(vf.createIRI(newResourceURI.toString()), DCTERMS.TITLE, null));
		assertFalse(renamedMetadata.contains(oldResourceIRI, null, null));
		assertTrue(context.getByResourceURI(newResourceURI).contains(named));
		assertTrue(context.getByResourceURI(oldResourceURI).isEmpty());
	}

	@Test
	public void setResourceURI_fromAnExternalToARepositoryURIAddsTheMetadataRelationsToTheTarget() {
		EntryImpl named = (EntryImpl) context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		EntryImpl target = (EntryImpl) context.createResource(null, GraphType.None, null, null);
		ValueFactory vf = rm.getValueFactory();
		IRI related = vf.createIRI("http://example.com/related");
		IRI repositoryIRI = named.getSesameResourceURI();
		IRI externalIRI = vf.createIRI("http://example.com/concepts/external");
		named.setResourceURI(URI.create(externalIRI.stringValue()));
		Model metadata = new LinkedHashModel();
		metadata.add(externalIRI, related, target.getSesameResourceURI());
		named.getLocalMetadata().setGraph(metadata);
		// only a statement between two repository resources is cached as an inverse relation
		assertTrue(target.getRelations().isEmpty());

		named.setResourceURI(URI.create(repositoryIRI.stringValue()));

		assertTrue(target.getRelations().contains(repositoryIRI, related, target.getSesameResourceURI()));
	}

	@Test
	public void setResourceURI_fromARepositoryToAnExternalURIRemovesTheMetadataRelationsFromTheTarget() {
		EntryImpl named = (EntryImpl) context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		EntryImpl target = (EntryImpl) context.createResource(null, GraphType.None, null, null);
		IRI related = rm.getValueFactory().createIRI("http://example.com/related");
		Model metadata = new LinkedHashModel();
		metadata.add(named.getSesameResourceURI(), related, target.getSesameResourceURI());
		named.getLocalMetadata().setGraph(metadata);
		assertFalse(target.getRelations().isEmpty());

		named.setResourceURI(URI.create("http://example.com/concepts/external"));

		assertTrue(target.getRelations().isEmpty());
	}

	@Test
	public void setResourceURI_onALinkRewritesTheResourceURIInItsMetadataAsSubjectOnly() {
		assertMetadataRenamedAsSubjectOnly(linkEntry);
	}

	@Test
	public void setResourceURI_onALocalNamedEntryRewritesTheResourceURIInItsMetadataAsSubjectOnly() {
		assertMetadataRenamedAsSubjectOnly(
				context.createResource(null, GraphType.None, ResourceType.NamedResource, null));
	}

	/** Renames the entry's resource and asserts that a self-reference keeps the old URI as object, as in 5.x. */
	private void assertMetadataRenamedAsSubjectOnly(Entry entry) {
		ValueFactory vf = rm.getValueFactory();
		IRI oldResourceIRI = vf.createIRI(entry.getResourceURI().toString());
		IRI newResourceIRI = vf.createIRI("http://example.com/renamed-subject-only");
		Model metadata = new LinkedHashModel();
		metadata.add(oldResourceIRI, DCTERMS.REPLACES, oldResourceIRI);
		entry.getLocalMetadata().setGraph(metadata);

		entry.setResourceURI(URI.create(newResourceIRI.stringValue()));

		Model renamed = entry.getLocalMetadata().getGraph();
		assertEquals(1, renamed.size());
		assertTrue(renamed.contains(newResourceIRI, DCTERMS.REPLACES, oldResourceIRI));
	}

	@Test
	public void setResourceURI_onALocalNamedEntrySurvivesAReloadFromTheStore() {
		EntryImpl named = (EntryImpl) context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		named.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		URI oldResourceURI = named.getResourceURI();
		URI newResourceURI = URI.create("http://example.com/concepts/reloaded");
		named.setResourceURI(newResourceURI);

		evictFromSoftCache(named);
		((ContextImpl) context).unpublishIndexes();
		Entry reloaded = context.get(named.getId());

		assertNotSame(named, reloaded);
		assertEquals(newResourceURI, reloaded.getResourceURI());
		assertEquals(ResourceType.NamedResource, reloaded.getResourceType());
		assertTrue(reloaded.getAllowedPrincipalsFor(AccessProperty.ReadResource).contains(daisy));
		assertTrue(context.getByResourceURI(newResourceURI).contains(reloaded));
		assertTrue(context.getByResourceURI(oldResourceURI).isEmpty());
	}

	@Test
	public void setResourceURI_onALocalFileKeepsItsDataAndDeletesItOnRemoval(@TempDir Path tempDataDir)
			throws Exception {
		rm.getConfiguration().setProperty(Settings.DATA_FOLDER, tempDataDir.toString());
		((Data) resourceEntry.getResource()).setData(
				new ByteArrayInputStream("file content".getBytes(StandardCharsets.UTF_8)));
		File dataFile = new File(new File(tempDataDir.toFile(), context.getEntry().getId()), resourceEntry.getId());
		URI newResourceURI = URI.create("http://example.com/files/renamed.xml");

		resourceEntry.setResourceURI(newResourceURI);

		assertEquals(newResourceURI, resourceEntry.getResourceURI());
		assertEquals("pom.xml", resourceEntry.getFilename());
		assertEquals("text/xml", resourceEntry.getMimetype());
		Data data = (Data) resourceEntry.getResource();
		assertEquals(newResourceURI, data.getURI());
		try (InputStream in = data.getData()) {
			assertEquals("file content", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
		context.remove(resourceEntry.getEntryURI());
		assertFalse(dataFile.exists());
	}

	@Test
	public void setResourceURI_onALocalEntryLeavesTheListsContainingItUnchanged() {
		List list = (List) listEntry.getResource();
		Entry named = context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		list.addChild(named.getEntryURI());

		named.setResourceURI(URI.create("http://example.com/concepts/listed"));

		assertTrue(list.getChildren().contains(named.getEntryURI()));
		assertEquals(Set.of(listEntry.getResourceURI()), named.getReferringListsInSameContext());
	}

	@Test
	public void setGraph_renamingALocalNamedEntryWithTheBodyEntrystoreJsSends() {
		EntryImpl named = (EntryImpl) context.createResource(null, GraphType.None, ResourceType.NamedResource, null);
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		named.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		IRI oldResourceIRI = named.getSesameResourceURI();
		IRI newResourceIRI = rm.getValueFactory().createIRI("http://example.com/concepts/put");
		// EntryInfo.setResourceURI: es:resource replaced and the old URI's statements moved to the new subject
		Model body = ModelUtil.replaceSubject(named.getGraph(), oldResourceIRI, newResourceIRI);
		body.remove(named.getSesameEntryURI(), RepositoryProperties.resource, oldResourceIRI);
		body.add(named.getSesameEntryURI(), RepositoryProperties.resource, newResourceIRI);

		named.setGraph(body);

		URI newResourceURI = URI.create(newResourceIRI.stringValue());
		assertEquals(newResourceURI, named.getResourceURI());
		assertEquals(ResourceType.NamedResource, named.getResourceType());
		assertTrue(named.getAllowedPrincipalsFor(AccessProperty.ReadResource).contains(daisy));
		assertTrue(context.getByResourceURI(newResourceURI).contains(named));
		assertFalse(named.getGraph().contains(oldResourceIRI, null, null));
	}

	private static Stream<Arguments> entrysOwnGraphURIs() {
		return Stream.of(
			ownGraph("entry URI", t -> t.linkEntry, Entry::getEntryURI),
			ownGraph("local metadata URI", t -> t.linkEntry, Entry::getLocalMetadataURI),
			ownGraph("relation URI", t -> t.linkEntry, Entry::getRelationURI),
			ownGraph("cached external metadata URI", t -> t.refLinkEntry, Entry::getCachedExternalMetadataURI));
	}

	private static Arguments ownGraph(String name, Function<EntryImplTest, Entry> pick, Function<Entry, URI> uri) {
		return arguments(name, pick, uri);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("entrysOwnGraphURIs")
	public void setResourceURI_refusesAURINamingOneOfTheEntrysOwnGraphs(String name,
			Function<EntryImplTest, Entry> pick, Function<Entry, URI> uri) {
		Entry entry = pick.apply(this);
		URI before = entry.getResourceURI();
		int statements = entry.getGraph().size();

		assertThrows(IllegalArgumentException.class, () -> entry.setResourceURI(uri.apply(entry)));

		assertEquals(before, entry.getResourceURI());
		assertEquals(statements, entry.getGraph().size());
	}

	@Test
	public void setResourceURI_refusesAUserTypedReference() {
		// the shape TestSuite ships: a Reference to a user, typed User, whose URI may be an ACL object
		Entry reference = context.createReference(null, URI.create("http://example.com/someone"), URI.create("http://example.com/someone-md"), null);
		reference.setGraphType(GraphType.User);

		assertThrows(IllegalArgumentException.class, () -> reference.setResourceURI(URI.create("http://example.com/renamed")));
	}

	@Test
	public void setGraph_refusesARenameOfALocalEntryBeforeClearingItsGraph() {
		((List) listEntry.getResource()).addChild(linkEntry.getEntryURI());
		EntryImpl impl = (EntryImpl) listEntry;
		Model body = new LinkedHashModel(listEntry.getGraph());
		body.remove(impl.getSesameEntryURI(), RepositoryProperties.resource, impl.getSesameResourceURI());
		body.add(impl.getSesameEntryURI(), RepositoryProperties.resource, rm.getValueFactory().createIRI(impl.getSesameResourceURI() + "-renamed"));
		int statements = listEntry.getGraph().size();

		assertThrows(IllegalArgumentException.class, () -> listEntry.setGraph(body));

		// refused before the graph is cleared, so nothing about the entry moved
		assertEquals(statements, listEntry.getGraph().size());
		assertEquals(GraphType.List, listEntry.getGraphType());
		assertTrue(((List) listEntry.getResource()).getChildren().contains(linkEntry.getEntryURI()));
	}

	@Test
	public void setResourceURI_onAReferenceToALocalEntrySkipsTheWrappedMetadata() {
		// external metadata under the repository base is another entry's local metadata, wrapped read-only
		ValueFactory vf = rm.getValueFactory();
		Model ownMetadata = new LinkedHashModel();
		ownMetadata.add(vf.createIRI(linkEntry.getResourceURI().toString()), DCTERMS.TITLE, vf.createLiteral("the link's own title"));
		linkEntry.getLocalMetadata().setGraph(ownMetadata);
		Entry reference = context.createReference(null, URI.create("http://example.com/refers"), linkEntry.getLocalMetadataURI(), null);
		assertInstanceOf(LocalMetadataWrapper.class, reference.getCachedExternalMetadata());

		reference.setResourceURI(URI.create("http://example.com/refers-renamed"));

		assertEquals(URI.create("http://example.com/refers-renamed"), reference.getResourceURI());
		Model untouched = linkEntry.getLocalMetadata().getGraph();
		assertEquals(1, untouched.size());
		assertTrue(untouched.contains(vf.createIRI(linkEntry.getResourceURI().toString()), DCTERMS.TITLE, vf.createLiteral("the link's own title")));
	}

	@Test
	public void setResourceURI_leavesMetadataAloneWhenItNeverNamedTheResource() {
		ValueFactory vf = rm.getValueFactory();
		Model unrelated = new LinkedHashModel();
		unrelated.add(vf.createIRI("http://example.com/unrelated"), DCTERMS.TITLE, vf.createLiteral("says nothing about the resource"));
		linkEntry.getLocalMetadata().setGraph(unrelated);
		// events fire synchronously, so a rewrite of the metadata is exactly one MetadataUpdated
		AtomicInteger metadataWrites = new AtomicInteger();
		RepositoryListener counter = new RepositoryListener() {
			@Override
			public void repositoryUpdated(RepositoryEventObject eventObject) {
				metadataWrites.incrementAndGet();
			}
		};
		rm.registerListener(counter, RepositoryEvent.MetadataUpdated);

		try {
			linkEntry.setResourceURI(URI.create("http://slashdot.org/renamed"));
		} finally {
			rm.unregisterListener(counter, RepositoryEvent.MetadataUpdated);
		}

		assertEquals(0, metadataWrites.get());
		Model untouched = linkEntry.getLocalMetadata().getGraph();
		assertEquals(1, untouched.size());
		assertTrue(untouched.contains(vf.createIRI("http://example.com/unrelated"), DCTERMS.TITLE, vf.createLiteral("says nothing about the resource")));
	}

	@Test
	public void setResourceURI_onALinkKeepsTypeAclMetadataAndIndex() {
		linkEntry.setGraphType(GraphType.List);
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		ValueFactory vf = rm.getValueFactory();
		URI oldResourceURI = linkEntry.getResourceURI();
		IRI oldResourceIRI = vf.createIRI(oldResourceURI.toString());
		Model metadata = new LinkedHashModel();
		metadata.add(oldResourceIRI, DCTERMS.TITLE, vf.createLiteral("kept across the rename"));
		linkEntry.getLocalMetadata().setGraph(metadata);
		URI newResourceURI = URI.create("http://slashdot.org/renamed");

		linkEntry.setResourceURI(newResourceURI);

		assertEquals(newResourceURI, linkEntry.getResourceURI());
		// type and resource-level ACL hang off the resource URI as subject inside the entry graph
		assertEquals(GraphType.List, linkEntry.getGraphType());
		assertTrue(linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource).contains(daisy));
		Model renamedMetadata = linkEntry.getLocalMetadata().getGraph();
		assertTrue(renamedMetadata.contains(vf.createIRI(newResourceURI.toString()), DCTERMS.TITLE, null));
		assertFalse(renamedMetadata.contains(oldResourceIRI, null, null));
		assertTrue(context.getByResourceURI(newResourceURI).contains(linkEntry));
		assertTrue(context.getByResourceURI(oldResourceURI).isEmpty());
	}

	@Test
	public void setResourceURI_onALinkReferenceRewritesTheCachedExternalMetadata() {
		ValueFactory vf = rm.getValueFactory();
		IRI oldResourceIRI = vf.createIRI(refLinkEntry.getResourceURI().toString());
		Model cached = new LinkedHashModel();
		cached.add(oldResourceIRI, DCTERMS.TITLE, vf.createLiteral("cached"));
		refLinkEntry.getCachedExternalMetadata().setGraph(cached);
		URI newResourceURI = URI.create("http://vk.se/renamed");

		refLinkEntry.setResourceURI(newResourceURI);

		Model renamed = refLinkEntry.getCachedExternalMetadata().getGraph();
		assertTrue(renamed.contains(vf.createIRI(newResourceURI.toString()), DCTERMS.TITLE, null));
		assertFalse(renamed.contains(oldResourceIRI, null, null));
	}

	@Test
	public void setResourceURI_mayTargetAURLAnotherLinkAlreadyUses() {
		URI shared = refLinkEntry.getResourceURI();

		linkEntry.setResourceURI(shared);

		Set<Entry> holders = context.getByResourceURI(shared);
		assertTrue(holders.contains(linkEntry));
		assertTrue(holders.contains(refLinkEntry));
	}

	@Test
	public void setResourceURI_keepsTheContributorTheMetadataWriteAdded() {
		// Mickey creates the entry and writes its metadata; Daisy renames. Her contributor triple can only
		// come from the rename's own internal metadata write, which the pre-fix snapshot predated
		pm.setAuthenticatedUserURI(pm.getPrincipalEntry("Mickey").getResourceURI());
		EntryImpl entry = (EntryImpl) context.createLink(null, URI.create("http://example.com/created-by-mickey"), null);
		ValueFactory vf = rm.getValueFactory();
		Model metadata = new LinkedHashModel();
		metadata.add(entry.getSesameResourceURI(), DCTERMS.TITLE, vf.createLiteral("names the resource, so the rename rewrites it"));
		entry.getLocalMetadata().setGraph(metadata);
		IRI daisy = vf.createIRI(pm.getPrincipalEntry("Daisy").getResourceURI().toString());
		assertFalse(entry.getGraph().contains(entry.getSesameEntryURI(), RepositoryProperties.Contributor, daisy));
		pm.setAuthenticatedUserURI(URI.create(daisy.stringValue()));

		entry.setResourceURI(URI.create("http://example.com/renamed-by-daisy"));

		assertTrue(entry.getGraph().contains(entry.getSesameEntryURI(), RepositoryProperties.Contributor, daisy));
	}

	@Test
	public void setGraph_renamingTheResourceKeepsTheTypeAndTheResourceAcl() {
		linkEntry.setGraphType(GraphType.List);
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		EntryImpl impl = (EntryImpl) linkEntry;
		IRI oldResourceURI = impl.getSesameResourceURI();
		IRI newResourceURI = rm.getValueFactory().createIRI("http://slashdot.org/renamed");
		// what a client PUTs back: the GET body with only es:resource changed
		Model body = new LinkedHashModel(linkEntry.getGraph());
		body.remove(impl.getSesameEntryURI(), RepositoryProperties.resource, oldResourceURI);
		body.add(impl.getSesameEntryURI(), RepositoryProperties.resource, newResourceURI);

		linkEntry.setGraph(body);

		assertEquals(URI.create(newResourceURI.stringValue()), linkEntry.getResourceURI());
		assertEquals(GraphType.List, linkEntry.getGraphType());
		assertTrue(linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource).contains(daisy));
	}

	@Test
	public void setResourceURI_updatesTheInverseRelationOnTheTargetEntry() {
		// only a statement between two repository resources is cached as an inverse relation, so the
		// link points at a local resource and is renamed to another one
		EntryImpl source = (EntryImpl) context.createLink(null, resourceEntry.getResourceURI(), null);
		EntryImpl target = (EntryImpl) context.createResource(null, GraphType.None, null, null);
		ValueFactory vf = source.getRepository().getValueFactory();
		IRI related = vf.createIRI("http://example.com/related");
		IRI oldResourceURI = source.getSesameResourceURI();
		Model graph = source.getGraph();
		graph.add(oldResourceURI, related, target.getSesameResourceURI());
		source.setGraph(graph);
		assertTrue(target.getRelations().contains(oldResourceURI, related, target.getSesameResourceURI()));
		URI newResourceURI = listEntry.getResourceURI();

		source.setResourceURI(newResourceURI);

		Model relations = target.getRelations();
		assertTrue(relations.contains(vf.createIRI(newResourceURI.toString()), related, target.getSesameResourceURI()));
		assertFalse(relations.contains(oldResourceURI, null, null));
	}

	@Test
	public void setResourceURI_keepsAnExternalMetadataURIThatEqualsTheResourceURI() {
		// what EntryScape's external SKOS import creates
		URI conceptURI = URI.create("http://example.com/terminology/concept");
		Entry linkRef = context.createLinkReference(null, conceptURI, conceptURI, null);
		URI newResourceURI = URI.create("http://example.com/terminology/concept-renamed");

		linkRef.setResourceURI(newResourceURI);

		assertEquals(newResourceURI, linkRef.getResourceURI());
		assertEquals(conceptURI, linkRef.getExternalMetadataURI());
		assertTrue(context.getByExternalMdURI(conceptURI).contains(linkRef));
		assertTrue(context.getByExternalMdURI(newResourceURI).isEmpty());
	}

	@Test
	public void setGraph_renamingTheResourceKeepsAnExternalMetadataURIThatEqualsIt() {
		URI conceptURI = URI.create("http://example.com/terminology/concept");
		EntryImpl linkRef = (EntryImpl) context.createLinkReference(null, conceptURI, conceptURI, null);
		IRI conceptIRI = linkRef.getSesameResourceURI();
		IRI newResourceIRI = rm.getValueFactory().createIRI("http://example.com/terminology/concept-renamed");
		// EntryInfo.setResourceURI in entrystore.js: es:externalMetadata is echoed unchanged
		Model body = ModelUtil.replaceSubject(linkRef.getGraph(), conceptIRI, newResourceIRI);
		body.remove(linkRef.getSesameEntryURI(), RepositoryProperties.resource, conceptIRI);
		body.add(linkRef.getSesameEntryURI(), RepositoryProperties.resource, newResourceIRI);

		linkRef.setGraph(body);

		assertEquals(URI.create(newResourceIRI.stringValue()), linkRef.getResourceURI());
		assertEquals(conceptURI, linkRef.getExternalMetadataURI());
		// reloaded from the store, so the es:mdHasEntry index triple is checked too
		evictFromSoftCache(linkRef);
		((ContextImpl) context).unpublishIndexes();
		Entry reloaded = context.get(linkRef.getId());
		assertEquals(conceptURI, reloaded.getExternalMetadataURI());
		assertTrue(context.getByExternalMdURI(conceptURI).contains(reloaded));
		assertTrue(context.getByResourceURI(URI.create(newResourceIRI.stringValue())).contains(reloaded));
	}

	@Test
	public void removeAllowedPrincipalsFor_reportsWhetherThePrincipalWasAllowed() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);

		assertTrue(linkEntry.removeAllowedPrincipalsFor(AccessProperty.ReadResource, daisy));
		assertFalse(linkEntry.removeAllowedPrincipalsFor(AccessProperty.ReadResource, daisy));
		assertFalse(linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource).contains(daisy));
	}

	@Test
	public void setAllowedPrincipalsFor_replacesTheWholeSet() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);

		linkEntry.setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of(donald));

		assertEquals(Set.of(donald), linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource));
		// the store, not the cache the call just installed, is what survives a reload
		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			IRI entryIRI = ((EntryImpl) linkEntry).getSesameEntryURI();
			assertFalse(rc.hasStatement(null, RepositoryProperties.Read, rc.getValueFactory().createIRI(daisy.toString()), false, entryIRI));
			assertTrue(rc.hasStatement(null, RepositoryProperties.Read, rc.getValueFactory().createIRI(donald.toString()), false, entryIRI));
		}
	}

	@Test
	public void addAllowedPrincipalsFor_leavesOtherPrincipalsAlone() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();

		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, donald);

		assertEquals(Set.of(daisy, donald), linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource));
	}

	@Test
	public void hasAllowedPrincipals_isFalseUntilAnAclIsSet() {
		assertFalse(linkEntry.hasAllowedPrincipals());

		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, pm.getPrincipalEntry("Daisy").getResourceURI());

		assertTrue(linkEntry.hasAllowedPrincipals());
	}

	@Test
	public void hasAllowedPrincipals_isFalseAfterRemovingTheLastPrincipal() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		assertTrue(linkEntry.hasAllowedPrincipals());

		assertTrue(linkEntry.removeAllowedPrincipalsFor(AccessProperty.ReadResource, daisy));

		assertFalse(linkEntry.hasAllowedPrincipals());
	}

	@Test
	public void hasAllowedPrincipals_isFalseAfterReplacingTheLastAclWithAnEmptySet() {
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, pm.getPrincipalEntry("Daisy").getResourceURI());
		assertTrue(linkEntry.hasAllowedPrincipals());

		linkEntry.setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of());

		assertFalse(linkEntry.hasAllowedPrincipals());
	}

	@Test
	public void hasAllowedPrincipals_preservesTheRepositoryConnectionFailure() {
		Repository unavailable = mock(Repository.class);
		var failure = new org.eclipse.rdf4j.repository.RepositoryException("Store unavailable");
		when(unavailable.getConnection()).thenThrow(failure);
		EntryImpl entry = new EntryImpl(rm, unavailable);

		RepositoryException thrown = assertThrows(RepositoryException.class, entry::hasAllowedPrincipals);

		assertSame(failure, thrown.getCause());
	}

	@Test
	public void refreshFromRepository_dropsEveryValueCachedFromTheEntryGraph() {
		EntryImpl link = (EntryImpl) linkEntry;
		link.setStatus(URI.create("http://example.com/status/draft"));
		assertFalse(link.hasAllowedPrincipals(), "precondition: cached as the entry graph was");
		assertNull(link.getOriginalList(), "precondition: cached as the entry graph was");
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI published = URI.create("http://example.com/status/published");
		IRI entryIRI = link.getSesameEntryURI();
		removeFromEntryGraph(link.getEntryURI(), RepositoryProperties.status);

		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			// written past the entry, as a context import adds to the entry graph of an entry it keeps
			rc.add(link.getSesameResourceURI(), RepositoryProperties.Read, iri(daisy.toString()), entryIRI);
			rc.add(entryIRI, RepositoryProperties.status, iri(published.toString()), entryIRI);
			rc.add(entryIRI, RepositoryProperties.originallyCreatedIn, iri(listEntry.getResourceURI().toString()),
					entryIRI);
			link.refreshFromRepository(rc);
		}

		assertTrue(link.hasAllowedPrincipals());
		assertEquals(published, link.getStatus());
		assertEquals(listEntry.getResourceURI().toString(), link.getOriginalList());
	}

	@Test
	public void setResourceURI_firesOneEntryUpdatedAfterUpdatingTheIndex() {
		URI oldURI = linkEntry.getResourceURI();
		URI newURI = URI.create("http://example.com/renamed");
		assertTrue(context.getByResourceURI(oldURI).contains(linkEntry));
		AtomicInteger events = new AtomicInteger();
		AtomicBoolean consistentAtEvent = new AtomicBoolean();
		RepositoryListener listener = new RepositoryListener() {
			@Override
			public void repositoryUpdated(RepositoryEventObject event) {
				events.incrementAndGet();
				consistentAtEvent.set(newURI.equals(linkEntry.getResourceURI())
						&& context.getByResourceURI(newURI).contains(linkEntry)
						&& !context.getByResourceURI(oldURI).contains(linkEntry));
			}
		};
		rm.registerListener(listener, RepositoryEvent.EntryUpdated);
		try {
			linkEntry.setResourceURI(newURI);
			// the second call is a no-op and must not fire again
			linkEntry.setResourceURI(newURI);
			assertEquals(1, events.get());
			assertTrue(consistentAtEvent.get());
		} finally {
			rm.unregisterListener(listener, RepositoryEvent.EntryUpdated);
		}
	}

	@Test
	public void setAllowedPrincipalsFor_firesOneEntryUpdatedThatSeesTheNewAcl() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		// a warm cache, which an event fired before the cache update would show stale
		linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource);

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> linkEntry.setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of(daisy)));

		assertEquals(java.util.List.of(
				new AclEvent(linkEntry.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(daisy))), events);
	}

	@Test
	public void setAllowedPrincipalsFor_narrowingRevokesTheDroppedPrincipalAndFiresEntryUpdated() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, donald);

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> linkEntry.setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of(donald)));

		assertEquals(java.util.List.of(
				new AclEvent(linkEntry.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(donald))), events);
		assertEquals(Set.of(donald), reload(linkEntry).getAllowedPrincipalsFor(AccessProperty.ReadResource));
	}

	@Test
	public void setAllowedPrincipalsFor_withTheCurrentAclFiresNothing() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> linkEntry.setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of(daisy)));

		assertEquals(java.util.List.of(), events);
	}

	@Test
	public void addAllowedPrincipalsFor_firesOneEntryUpdatedThatSeesTheAddedPrincipal() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		// a warm cache, which an event fired before the cache update would show stale
		linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource);

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy));

		assertEquals(java.util.List.of(
				new AclEvent(linkEntry.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(daisy))), events);
	}

	@Test
	public void removeAllowedPrincipalsFor_firesOneEntryUpdatedThatNoLongerSeesThePrincipal() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		linkEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		// a warm cache, which an event fired before the cache update would show stale
		linkEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource);

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> linkEntry.removeAllowedPrincipalsFor(AccessProperty.ReadResource, daisy));

		assertEquals(java.util.List.of(
				new AclEvent(linkEntry.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of())), events);
	}

	@Test
	public void removeAllowedPrincipalsFor_ofAnUnlistedPrincipalFiresNothing() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> linkEntry.removeAllowedPrincipalsFor(AccessProperty.ReadResource, daisy));

		assertEquals(java.util.List.of(), events);
	}

	@Test
	public void addAllowedPrincipalsFor_guestOnAContextEntryAlsoFiresEntryAclGuestUpdated() {
		Entry contextEntry = context.getEntry();
		URI guest = pm.getGuestUser().getURI();

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> contextEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, guest));

		assertEquals(java.util.List.of(
				new AclEvent(contextEntry.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(guest)),
				new AclEvent(contextEntry.getEntryURI(), RepositoryEvent.EntryAclGuestUpdated, Set.of(guest))), events);
	}

	@Test
	public void removeAllowedPrincipalsFor_guestOnAContextEntryAlsoFiresEntryAclGuestUpdated() {
		Entry contextEntry = context.getEntry();
		URI guest = pm.getGuestUser().getURI();
		contextEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, guest);

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> contextEntry.removeAllowedPrincipalsFor(AccessProperty.ReadResource, guest));

		assertEquals(java.util.List.of(
				new AclEvent(contextEntry.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of()),
				new AclEvent(contextEntry.getEntryURI(), RepositoryEvent.EntryAclGuestUpdated, Set.of())), events);
	}

	@Test
	public void addAllowedPrincipalsFor_userOnAContextEntryFiresOnlyEntryUpdated() {
		Entry contextEntry = context.getEntry();
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();

		var events = recordAclEvents(AccessProperty.ReadResource,
				() -> contextEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy));

		assertEquals(java.util.List.of(
				new AclEvent(contextEntry.getEntryURI(), RepositoryEvent.EntryUpdated, Set.of(daisy))), events);
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(EntryType.class)
	public void addAllowedPrincipalsFor_storesTheMetadataAclOnTheMetadataUriOfEveryEntryType(EntryType type) {
		Entry entry = reload(switch (type) {
			case Local -> resourceEntry;
			case Link -> linkEntry;
			case Reference -> refEntry;
			case LinkReference -> refLinkEntry;
		});
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();

		entry.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, daisy);

		try (RepositoryConnection rc = rm.getRepository().getConnection()) {
			assertTrue(rc.hasStatement(iri(metadataUriOf(entry)), RepositoryProperties.Read, iri(daisy.toString()),
					false, iri(entry.getEntryURI().toString())));
		}
		assertEquals(Set.of(daisy), reload(entry).getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
	}

	@Test
	public void getAllowedPrincipalsFor_metadataOfAReloadedReferenceIgnoresTheResourceAndAdministerGrants() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		refEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		refEntry.addAllowedPrincipalsFor(AccessProperty.WriteResource, daisy);
		refEntry.addAllowedPrincipalsFor(AccessProperty.Administer, donald);

		Entry reference = reloadedReferenceWithoutLocalMetadata();

		assertEquals(Set.of(), reference.getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
		assertEquals(Set.of(), reference.getAllowedPrincipalsFor(AccessProperty.WriteMetadata));
	}

	@Test
	public void getAllowedPrincipalsFor_metadataOfAReloadedReferenceReadsTheGrantOnItsMetadataUri() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		Entry reference = reloadedReferenceWithoutLocalMetadata();
		// the entry graph as EntryScape writes it, with the grant on {context}/metadata/{id}
		Model graph = reference.getGraph();
		graph.add(iri(metadataUriOf(reference)), RepositoryProperties.Read, iri(daisy.toString()));
		reference.setGraph(graph);

		assertEquals(Set.of(daisy), reference.getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
		assertEquals(Set.of(), reference.getAllowedPrincipalsFor(AccessProperty.ReadResource));
		assertEquals(Set.of(daisy), reload(reference).getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
	}

	@Test
	public void getAllowedPrincipalsFor_freshAndReloadedReferenceAgree() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		refEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		refEntry.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, donald);

		Entry reloaded = reloadedReferenceWithoutLocalMetadata();

		for (AccessProperty prop : AccessProperty.values()) {
			assertEquals(refEntry.getAllowedPrincipalsFor(prop), reloaded.getAllowedPrincipalsFor(prop), prop.name());
		}
	}

	@Test
	public void setAllowedPrincipalsFor_metadataOfAReloadedReferenceKeepsTheResourceAndAdministerGrants() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		refEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		refEntry.addAllowedPrincipalsFor(AccessProperty.Administer, donald);
		Entry reference = reloadedReferenceWithoutLocalMetadata();

		reference.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(donald));

		Entry reloaded = reload(reference);
		assertEquals(Set.of(donald), reloaded.getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
		assertEquals(Set.of(daisy), reloaded.getAllowedPrincipalsFor(AccessProperty.ReadResource));
		assertEquals(Set.of(donald), reloaded.getAllowedPrincipalsFor(AccessProperty.Administer));
	}

	@Test
	public void setAllowedPrincipalsFor_emptyMetadataSetOnAReloadedReferenceKeepsTheResourceAndAdministerGrants() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		URI donald = pm.getPrincipalEntry("Donald").getResourceURI();
		refEntry.addAllowedPrincipalsFor(AccessProperty.WriteResource, daisy);
		refEntry.addAllowedPrincipalsFor(AccessProperty.Administer, donald);
		Entry reference = reloadedReferenceWithoutLocalMetadata();

		reference.setAllowedPrincipalsFor(AccessProperty.WriteMetadata, Set.of());

		Entry reloaded = reload(reference);
		assertEquals(Set.of(daisy), reloaded.getAllowedPrincipalsFor(AccessProperty.WriteResource));
		assertEquals(Set.of(donald), reloaded.getAllowedPrincipalsFor(AccessProperty.Administer));
	}

	@Test
	public void removeAllowedPrincipalsFor_metadataOfAReloadedReferenceKeepsTheResourceGrant() {
		URI daisy = pm.getPrincipalEntry("Daisy").getResourceURI();
		refEntry.addAllowedPrincipalsFor(AccessProperty.ReadResource, daisy);
		refEntry.addAllowedPrincipalsFor(AccessProperty.ReadMetadata, daisy);
		Entry reference = reloadedReferenceWithoutLocalMetadata();
		// warms the per-property caches, which the removal must leave in line with the store
		assertEquals(Set.of(daisy), reference.getAllowedPrincipalsFor(AccessProperty.ReadResource));
		assertEquals(Set.of(daisy), reference.getAllowedPrincipalsFor(AccessProperty.ReadMetadata));

		assertTrue(reference.removeAllowedPrincipalsFor(AccessProperty.ReadMetadata, daisy));

		assertEquals(Set.of(), reference.getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
		assertEquals(Set.of(daisy), reference.getAllowedPrincipalsFor(AccessProperty.ReadResource));
		assertEquals(Set.of(daisy), reload(reference).getAllowedPrincipalsFor(AccessProperty.ReadResource));
	}

	/** Drops the entry from the cache and loads it from the store, as after a cache eviction or a restart. */
	private Entry reload(Entry entry) {
		evictFromSoftCache(entry);
		return context.get(entry.getId());
	}

	/** {@link #refEntry} loaded from the store: created without an entry graph, it has no es:metadata. */
	private Entry reloadedReferenceWithoutLocalMetadata() {
		Entry reloaded = reload(refEntry);
		assertNull(reloaded.getLocalMetadataURI());
		return reloaded;
	}

	private String metadataUriOf(Entry entry) {
		return rm.getRepositoryURL() + context.getEntry().getId() + "/metadata/" + entry.getId();
	}
}
