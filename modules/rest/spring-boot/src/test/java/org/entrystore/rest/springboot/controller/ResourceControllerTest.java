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

package org.entrystore.rest.springboot.controller;

import org.entrystore.Entry;
import org.entrystore.rest.springboot.model.dto.ResourceRepresentation;
import org.entrystore.rest.springboot.service.EntryService;
import org.entrystore.rest.springboot.service.ResourceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResourceControllerTest {

	private final EntryService entryService = mock(EntryService.class);
	private final ResourceService resourceService = mock(ResourceService.class);

	private final ResourceController controller = new ResourceController(entryService, resourceService);

	@BeforeEach
	void aPngFileIsTheResource() {
		Entry entry = mock(Entry.class);
		when(entryService.getEntryByContextIdAndEntryId("1", "2")).thenReturn(entry);
		when(resourceService.getResourceRepresentation(eq(entry), any())).thenReturn(
				new ResourceRepresentation.FileDownload(new File("picture.png"), MediaType.IMAGE_PNG, "picture.png", null));
	}

	@Test
	void getResource_ofAFileDisplayedInline_withInlineDisplaySwitchedOff_answersAttachment() {
		ReflectionTestUtils.setField(controller, "allowContentDispositionInline", false);

		ContentDisposition disposition = getResource().getHeaders().getContentDisposition();

		assertTrue(disposition.isAttachment());
		assertEquals("picture.png", disposition.getFilename());
	}

	@Test
	void getResource_ofAFileDisplayedInline_withInlineDisplaySwitchedOn_answersInline() {
		ReflectionTestUtils.setField(controller, "allowContentDispositionInline", true);

		ContentDisposition disposition = getResource().getHeaders().getContentDisposition();

		assertTrue(disposition.isInline());
		assertEquals("picture.png", disposition.getFilename());
	}

	private ResponseEntity<Object> getResource() {
		return controller.getResource("1", "2", null, null, null, 50, null, null, "en", null, null, "*/*", null,
				new MockHttpServletResponse(), null);
	}
}
