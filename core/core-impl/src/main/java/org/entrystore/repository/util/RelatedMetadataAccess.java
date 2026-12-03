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

import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.entrystore.Entry;
import org.entrystore.EntryType;
import org.entrystore.GraphType;
import org.entrystore.PrincipalManager;
import org.entrystore.PrincipalManager.AccessProperty;
import org.entrystore.impl.ContextManagerImpl;
import org.entrystore.impl.LocalMetadataWrapper;
import org.entrystore.impl.RepositoryProperties;
import org.entrystore.repository.RepositoryManager;

import java.net.URI;
import java.util.HashSet;
import java.util.Set;

/**
 * Decides whether the indexer may copy a related entry's metadata into an entry's {@code related.*} fields.
 * {@link SolrReadAccessFilter} admits a document by the read access of its own entry, so the metadata copied into it
 * must be readable by every caller who may read that entry when it is indexed. A later change to the related entry's
 * own ACL, to the guest grant of another context, or to the access of the user named by the entry's resource URI
 * reaches the copy only with the entry's next reindex. It applies the ReadMetadata rule of
 * {@link PrincipalManager#checkAuthenticatedUserAuthorized}, which {@link SolrReadAccessFilter} evaluates in Solr; a
 * change to it must be made in all three places.
 * <p>
 * Only a context of graph type Context has its entries indexed again on an ACL change, and only when its guest grant
 * changes. So a context's guest grant counts only for such a context, and the other principals of a context's ACL
 * count only where both entries take their readers from that same context, so that a change to it affects both
 * alike.
 */
@Slf4j
@UtilityClass
class RelatedMetadataAccess {

	/**
	 * Whether every caller who may read the metadata of {@code main} may read all metadata of {@code related},
	 * including that of a local entry it references, which its metadata graph holds. Principal URIs are compared
	 * without resolving groups, so a copy that every reader could read may be refused. An entry whose ACL names a
	 * principal that is no valid URI is not copied; a failure to read the store propagates. Must run as the admin, as
	 * indexing does.
	 */
	static boolean mayCopy(Entry main, Entry related) {
		try {
			return covers(main, related) && targetCovered(main, related) && selfReaderMayRead(main, related);
		} catch (IllegalArgumentException e) {
			log.warn("Not indexing the metadata of {} as related to {}: {}", related.getEntryURI(),
					main.getEntryURI(), e.getMessage(), e);
			return false;
		}
	}

	/**
	 * Whether every reader of {@code main} may read {@code source}: the guest may read it, through its own ACL or the
	 * ACL of a context of graph type Context, or both are in the same context and either neither has an ACL of its
	 * own, or both have one and that of {@code source} names all principals that the one of {@code main} grants
	 * ReadMetadata. Only the guest's own URI counts: a group the guest is a member of grants no other caller.
	 */
	private static boolean covers(Entry main, Entry source) {
		URI guest = source.getRepositoryManager().getPrincipalManager().getGuestUser().getURI();
		Set<URI> guestGrants = GraphType.Context.equals(source.getContext().getEntry().getGraphType())
				? readPrincipals(source)
				: source.hasAllowedPrincipals() ? ownReadPrincipals(source) : Set.of();
		if (guestGrants.contains(guest)) {
			return true;
		}
		if (!main.getContext().getURI().equals(source.getContext().getURI())
				|| main.hasAllowedPrincipals() != source.hasAllowedPrincipals()) {
			return false;
		}
		return !main.hasAllowedPrincipals() || ownReadPrincipals(source).containsAll(ownReadPrincipals(main));
	}

	/**
	 * The principals that grant ReadMetadata on an entry: the owners of its context and, if it has an ACL of its own,
	 * its {@linkplain #ownReadPrincipals own}, else its context's ReadResource and WriteResource principals.
	 */
	private static Set<URI> readPrincipals(Entry entry) {
		Entry contextEntry = entry.getContext().getEntry();
		Set<URI> principals = new HashSet<>(contextEntry.getAllowedPrincipalsFor(AccessProperty.Administer));
		if (entry.hasAllowedPrincipals()) {
			principals.addAll(ownReadPrincipals(entry));
		} else {
			principals.addAll(contextEntry.getAllowedPrincipalsFor(AccessProperty.ReadResource));
			principals.addAll(contextEntry.getAllowedPrincipalsFor(AccessProperty.WriteResource));
		}
		return principals;
	}

	/** The principals that the entry's own ACL grants ReadMetadata: Administer, ReadMetadata and WriteMetadata. */
	private static Set<URI> ownReadPrincipals(Entry entry) {
		Set<URI> principals = new HashSet<>(entry.getAllowedPrincipalsFor(AccessProperty.Administer));
		principals.addAll(entry.getAllowedPrincipalsFor(AccessProperty.ReadMetadata));
		principals.addAll(entry.getAllowedPrincipalsFor(AccessProperty.WriteMetadata));
		return principals;
	}

	/**
	 * {@link #covers} for the local entry whose metadata a reference's metadata graph holds, the one
	 * {@link SolrSearchIndex} indexes in {@value SolrSearchIndex#FIELD_REFERENCED_ENTRY}; true for an entry that is no
	 * such reference or whose target does not exist. A target whose data is corrupt fails.
	 */
	private static boolean targetCovered(Entry main, Entry related) {
		if ((related.getEntryType() != EntryType.Reference && related.getEntryType() != EntryType.LinkReference)
				|| !(related.getCachedExternalMetadata() instanceof LocalMetadataWrapper wrapper)
				|| !(wrapper.getReferencedEntryURI() instanceof URI targetURI)) {
			return true;
		}
		RepositoryManager rm = related.getRepositoryManager();
		Entry target;
		try {
			target = rm.getContextManager().getEntry(targetURI);
		} catch (RuntimeException failure) {
			if (!CorruptData.isCorruptDataOf(failure, targetURI, rm.getRepositoryURL())) {
				throw failure;
			}
			log.warn("Not indexing the metadata of {} as related metadata, since entry {} it refers to cannot be "
					+ "loaded: {}", related.getEntryURI(), targetURI, CorruptData.describe(failure));
			return false;
		}
		return target == null || covers(main, target);
	}

	/**
	 * Whether the user whose URI is the resource URI of {@code main}, who may read it whatever its ACL, may read all
	 * metadata of {@code related}. True if that URI names no principal or a group; false if it names no user that
	 * exists, since a session can outlive its user and the access check denies such a principal everything.
	 */
	private static boolean selfReaderMayRead(Entry main, Entry related) {
		URI selfReader = main.getResourceURI();
		PrincipalManager pm = main.getRepositoryManager().getPrincipalManager();
		String principalResources = pm.getURI() + "/" + RepositoryProperties.DATA_PATH + "/";
		if (!selfReader.toString().startsWith(principalResources) || pm.getGroup(selfReader) != null) {
			return true;
		}
		if (pm.getUser(selfReader) == null) {
			return false;
		}
		URI currentUser = pm.getAuthenticatedUserURI();
		try {
			pm.setAuthenticatedUserURI(selfReader);
			return ContextManagerImpl.isEntryMetadataReadable(related);
		} finally {
			pm.setAuthenticatedUserURI(currentUser);
		}
	}
}
