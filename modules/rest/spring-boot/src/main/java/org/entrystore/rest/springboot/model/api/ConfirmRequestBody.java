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

package org.entrystore.rest.springboot.model.api;

/**
 * Body of a sign-up / password-reset confirmation request. {@code confirm} is the token from the emailed link.
 * A sign-up is confirmed with the email and password chosen at sign-up, a password reset with the account's
 * email and the new password. In legacy confirmation mode only {@code confirm} is read.
 */
public record ConfirmRequestBody(
	String confirm,
	String email,
	String password) {
}
