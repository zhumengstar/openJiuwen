/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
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

package com.openjiuwen.edp.a2a.gateway;

/**
 * Disposition of an incoming artifact chunk (LLD Feat-Func-028 §5.2).
 *
 * @since 0.1.2
 */
public enum EdpaA2aChunkDisposition {
    /** All Part content fields empty: pass through to the frontend only, never a business result. */
    FRONTEND_ONLY,
    /** At least one Part content field non-empty: enters EDPA result extraction. */
    EDPA_PROCESS
}
