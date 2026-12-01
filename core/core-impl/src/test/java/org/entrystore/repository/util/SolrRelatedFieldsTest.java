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

import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.common.SolrInputDocument;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.DCTERMS;
import org.entrystore.Context;
import org.entrystore.Entry;
import org.entrystore.GraphType;
import org.entrystore.Group;
import org.entrystore.PrincipalManager.AccessProperty;
import org.entrystore.impl.AbstractCoreTest;
import org.entrystore.impl.RepositoryProperties;
import org.entrystore.repository.config.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Which related entries' metadata the indexer copies into an entry's {@code related.*} fields: only metadata that
 * every caller who may read the entry may read. Authorization checks stay on, as in production.
 */
class SolrRelatedFieldsTest extends AbstractCoreTest {

	private static final ValueFactory vf = SimpleValueFactory.getInstance();

	private static final IRI RELATED = vf.createIRI("https://example.org/test/related");

	private static final IRI RELATED_GLOBAL = vf.createIRI("https://example.org/test/relatedGlobal");

	private static final String RELATED_TITLE_FIELD = "related.metadata.predicate.literal_s."
			+ Hashing.hash(DCTERMS.TITLE.stringValue(), HashType.MD5).substring(0, 8);

	private static final String RELATED_TITLE = "Related title";

	private SolrSearchIndex index;

	private URI guest;

	private URI alice;

	private URI bob;

	@BeforeEach
	@Override
	public void setUp() {
		super.setUp();
		rm.getConfiguration().setProperty(Settings.SOLR_RELATED, "on");
		rm.getConfiguration().setProperties(Settings.SOLR_RELATED_PROPERTIES,
				List.of(RELATED.stringValue(), RELATED_GLOBAL.stringValue() + ",global"));
		pm.setAuthenticatedUserURI(pm.getAdminUser().getURI());
		guest = pm.getGuestUser().getURI();
		alice = newUser();
		bob = newUser();
		index = new SolrSearchIndex(rm, mock(SolrClient.class));
	}

	@AfterEach
	public void shutDownIndex() {
		index.shutdown();
	}

	@Test
	void relatedEntryWithoutAclInTheSameContextIsCopied() {
		Context context = contextReadableBy(alice);
		Entry related = entryWithTitle(context);
		Entry main = entryRelatedTo(context, RELATED, related);

		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	@Test
	void relatedEntryInAContextReadableByOthersIsNotCopied() {
		Entry related = entryWithTitle(contextReadableBy(alice));
		Entry main = entryRelatedTo(contextReadableBy(guest), RELATED_GLOBAL, related);

		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryWhoseAclGrantsOnlyAdministerIsNotCopied() {
		Context context = contextReadableBy(guest);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.Administer, Set.of(alice));
		Entry main = entryRelatedTo(context, RELATED, related);

		// the entry's own ACL replaces the context's, so only Alice and the context's owners may read it
		assertEquals(List.of(), relatedTitles(main));
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(GuestGrant.class)
	void relatedEntryReadableByTheGuestIsCopiedFromAnotherContext(GuestGrant grant) {
		Context relatedContext = contextReadableBy(bob);
		Entry related = entryWithTitle(relatedContext);
		Entry grantor = grant.onContext ? relatedContext.getEntry() : related;
		grantor.setAllowedPrincipalsFor(grant.property, Set.of(guest));
		Entry main = entryRelatedTo(contextReadableBy(alice), RELATED_GLOBAL, related);

		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	@Test
	void relatedEntryGrantingTheGuestOnlyReadResourceIsNotCopied() {
		Entry related = entryWithTitle(contextReadableBy(bob));
		related.setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of(guest));
		Entry main = entryRelatedTo(contextReadableBy(guest), RELATED_GLOBAL, related);

		// unlike its context's, an entry's own ReadResource grants no ReadMetadata
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryGrantingTheGuestOnlyWriteResourceIsNotCopied() {
		Entry related = entryWithTitle(contextReadableBy(bob));
		related.setAllowedPrincipalsFor(AccessProperty.WriteResource, Set.of(guest));
		Entry main = entryRelatedTo(contextReadableBy(guest), RELATED_GLOBAL, related);

		// unlike its context's, an entry's own WriteResource grants no ReadMetadata
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryPublicThroughASystemContextIsNotCopiedIntoAnEntryWithAnAcl() {
		pm.getEntry().setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of(guest));
		Entry related = titled(pm.createLink(null, URI.create("https://example.org/related"), null));
		Entry main = pm.createLink(null, URI.create("https://example.org/main"), null);
		relate(main, RELATED, related);
		main.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));

		// a system context's entries are not indexed again when its guest grant changes
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryWithAnAclOfItsOwnIsNotCopiedIntoAnEntryWithout() {
		Context context = contextReadableBy(alice);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));
		Entry main = entryRelatedTo(context, RELATED, related);

		// a reader added to the context would read the entry but not the related one, and only a change of the
		// guest's access indexes the context's entries again
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryWithoutAnAclOfItsOwnIsNotCopiedIntoAnEntryWithOne() {
		Context context = contextReadableBy(alice);
		Entry related = entryWithTitle(context);
		Entry main = entryRelatedTo(context, RELATED, related);
		main.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));

		// Alice, removed from the context, would still read the entry but not the related one
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryInAnotherContextWithTheSameAclIsNotCopied() {
		Entry related = entryWithTitle(contextReadableBy(alice));
		related.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));
		Entry main = entryRelatedTo(contextReadableBy(alice), RELATED_GLOBAL, related);
		main.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));

		// an owner added to the entry's context would read the entry but not the related one
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryNotNamingAnAdministratorOfTheEntryIsNotCopied() {
		Context context = contextReadableBy(bob);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(bob));
		Entry main = entryRelatedTo(context, RELATED, related);
		main.setAllowedPrincipalsFor(AccessProperty.Administer, Set.of(alice));

		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryNotNamingAWriterOfTheEntryIsNotCopied() {
		Context context = contextReadableBy(bob);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(bob));
		Entry main = entryRelatedTo(context, RELATED, related);
		main.setAllowedPrincipalsFor(AccessProperty.WriteMetadata, Set.of(alice));

		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryReadableByMorePrincipalsIsCopied() {
		Context context = contextReadableBy(bob);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice, bob));
		Entry main = entryRelatedTo(context, RELATED, related);
		main.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));

		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	@Test
	void relatedEntryReadableByOtherPrincipalsIsNotCopied() {
		Context context = contextReadableBy(guest);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(bob));
		Entry main = entryRelatedTo(context, RELATED, related);
		main.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));

		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryWritableByMorePrincipalsIsCopied() {
		Context context = contextReadableBy(bob);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.WriteMetadata, Set.of(alice));
		Entry main = entryRelatedTo(context, RELATED, related);
		main.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(alice));

		// WriteMetadata implies ReadMetadata
		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	@Test
	void relatedEntryWhoseAclNamesOnlyAnotherSubjectIsNotCopied() {
		Context context = contextReadableBy(guest);
		Entry related = entryWithTitle(context);
		Model entryInfo = related.getGraph();
		entryInfo.add(vf.createIRI("https://example.org/other-subject"), RepositoryProperties.Read, iri(guest));
		related.setGraph(entryInfo);
		Entry main = entryRelatedTo(context, RELATED, related);

		// such an ACL grants no principal on the entry, yet still replaces the context's
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryReadableOnlyThroughAGroupOfTheGuestIsNotCopied() {
		Group guests = (Group) pm.createResource(null, GraphType.Group, null, null).getResource();
		guests.addMember(pm.getGuestUser());
		Context context = contextReadableBy(guest);
		Entry related = entryWithTitle(context);
		related.setAllowedPrincipalsFor(AccessProperty.ReadMetadata, Set.of(guests.getURI()));
		Entry main = entryRelatedTo(context, RELATED, related);

		// other callers are not members of the guest's group
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryWhoseAclNamesAnUnparsablePrincipalIsNotCopied() {
		Context context = contextReadableBy(guest);
		Entry related = entryWithTitle(context);
		Model entryInfo = related.getGraph();
		entryInfo.add(iri(related.getLocalMetadataURI()), RepositoryProperties.Read,
				vf.createIRI("https://example.org/a b"));
		related.setGraph(entryInfo);
		Entry main = entryRelatedTo(context, RELATED, related);

		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void referenceToAnEntryReadableByTheGuestIsCopied() {
		Entry target = entryWithTitle(contextReadableBy(guest));
		Context context = contextReadableBy(guest);
		Entry reference = context.createReference(null, URI.create("https://example.org/referenced"),
				target.getLocalMetadataURI(), null);
		Entry main = entryRelatedTo(context, RELATED, reference);

		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	@Test
	void referenceToAnEntryInAContextReadableByOthersIsNotCopied() {
		Entry target = entryWithTitle(contextReadableBy(alice));
		Context context = contextReadableBy(guest);
		Entry reference = context.createReference(null, URI.create("https://example.org/referenced"),
				target.getLocalMetadataURI(), null);
		Entry main = entryRelatedTo(context, RELATED, reference);

		// the reference's metadata graph holds the target's metadata
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void linkReferenceToAnEntryReadableByTheGuestIsCopied() {
		Entry target = entryWithTitle(contextReadableBy(guest));
		Context context = contextReadableBy(guest);
		Entry linkReference = context.createLinkReference(null, URI.create("https://example.org/referenced"),
				target.getLocalMetadataURI(), null);
		Entry main = entryRelatedTo(context, RELATED, linkReference);

		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	@Test
	void linkReferenceToAnEntryInAContextReadableByOthersIsNotCopied() {
		Entry target = entryWithTitle(contextReadableBy(alice));
		Context context = contextReadableBy(guest);
		Entry linkReference = context.createLinkReference(null, URI.create("https://example.org/referenced"),
				target.getLocalMetadataURI(), null);
		Entry main = entryRelatedTo(context, RELATED, linkReference);

		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void linkReferenceToACorruptEntryIsNotCopied() {
		Entry target = entryWithTitle(contextReadableBy(guest));
		Context context = contextReadableBy(guest);
		Entry linkReference = titled(context.createLinkReference(null, URI.create("https://example.org/referenced"),
				target.getLocalMetadataURI(), null));
		removeFromEntryGraph(target.getEntryURI(), RepositoryProperties.resource);
		evictFromSoftCache(target);
		Entry main = entryRelatedTo(context, RELATED, linkReference);

		// who may read the target cannot be told, so not even the reference's own metadata is copied
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryOfALinkToAUserWhoMayNotReadItIsNotCopied() {
		Context context = contextReadableBy(bob);
		Entry related = entryWithTitle(context);
		Entry main = linkRelatedTo(context, alice, related);

		// Alice may read the link, whose resource URI is her own URI
		assertEquals(List.of(), relatedTitles(main));
		// the check ran as Alice and switched back
		assertEquals(pm.getAdminUser().getURI(), pm.getAuthenticatedUserURI());
	}

	@Test
	void relatedEntryOfALinkToAUserWhoMayReadItIsCopied() {
		Context context = contextReadableBy(alice);
		Entry related = entryWithTitle(context);
		Entry main = linkRelatedTo(context, alice, related);

		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	@Test
	void relatedEntryOfALinkToARemovedUserIsNotCopied() {
		Entry user = pm.createResource(null, GraphType.User, null, null);
		pm.remove(user.getEntryURI());
		Context context = contextReadableBy(bob);
		Entry related = entryWithTitle(context);
		Entry main = linkRelatedTo(context, user.getResourceURI(), related);

		// a session can outlive its user and still read the link, whose resource URI is its own
		assertEquals(List.of(), relatedTitles(main));
	}

	@Test
	void relatedEntryOfALinkToAGroupIsCopiedByTheAcl() {
		URI group = pm.createResource(null, GraphType.Group, null, null).getResourceURI();
		Context context = contextReadableBy(bob);
		Entry related = entryWithTitle(context);
		Entry main = linkRelatedTo(context, group, related);

		// no caller has a group's URI as their own
		assertEquals(List.of(RELATED_TITLE), relatedTitles(main));
	}

	private URI newUser() {
		return pm.createResource(null, GraphType.User, null, null).getResourceURI();
	}

	private Context contextReadableBy(URI principal) {
		Context context = newContext();
		context.getEntry().setAllowedPrincipalsFor(AccessProperty.ReadResource, Set.of(principal));
		return context;
	}

	private Entry entryWithTitle(Context context) {
		return titled(context.createResource(null, GraphType.None, null, null));
	}

	private static Entry titled(Entry entry) {
		entry.getLocalMetadata().setGraph(new LinkedHashModel(List.of(
				vf.createStatement(iri(entry.getResourceURI()), DCTERMS.TITLE, vf.createLiteral(RELATED_TITLE)))));
		return entry;
	}

	private Entry entryRelatedTo(Context context, IRI property, Entry related) {
		Entry main = context.createResource(null, GraphType.None, null, null);
		relate(main, property, related);
		return main;
	}

	private Entry linkRelatedTo(Context context, URI resourceURI, Entry related) {
		Entry main = context.createLink(null, resourceURI, null);
		relate(main, RELATED, related);
		return main;
	}

	private static void relate(Entry main, IRI property, Entry related) {
		main.getLocalMetadata().setGraph(new LinkedHashModel(List.of(
				vf.createStatement(iri(main.getResourceURI()), property, iri(related.getResourceURI())))));
	}

	private List<Object> relatedTitles(Entry main) {
		SolrInputDocument doc = index.constructSolrInputDocument(main, false);
		return List.copyOf(Objects.requireNonNullElse(doc.getFieldValues(RELATED_TITLE_FIELD), List.of()));
	}

	private static IRI iri(URI uri) {
		return vf.createIRI(uri.toString());
	}

	/** Where the guest is granted access: on the related entry itself, or on its context, which it inherits. */
	enum GuestGrant {
		ENTRY_ADMINISTER(false, AccessProperty.Administer),
		ENTRY_READ_METADATA(false, AccessProperty.ReadMetadata),
		ENTRY_WRITE_METADATA(false, AccessProperty.WriteMetadata),
		CONTEXT_ADMINISTER(true, AccessProperty.Administer),
		CONTEXT_READ_RESOURCE(true, AccessProperty.ReadResource),
		CONTEXT_WRITE_RESOURCE(true, AccessProperty.WriteResource);

		private final boolean onContext;

		private final AccessProperty property;

		GuestGrant(boolean onContext, AccessProperty property) {
			this.onContext = onContext;
			this.property = property;
		}
	}
}
