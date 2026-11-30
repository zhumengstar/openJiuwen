/**
 * SPDX-License-Identifier: MIT
 * Source: shadcn/ui (https://ui.shadcn.com) — cn() utility, MIT-licensed.
 * See: https://github.com/shadcn-ui/ui/blob/main/LICENSE
 */

import { clsx, type ClassValue } from "clsx"
import { twMerge } from "tailwind-merge"

export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs))
}
