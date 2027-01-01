/* Minimal stand-in for Samba's replace.h, enough to build talloc.c standalone with
 * the Android NDK. talloc only needs the standard headers, a few helper macros, the
 * version numbers the waf build normally generates, and memset_explicit (defined in
 * replace.c next to this file). */
#ifndef ALINUX_TALLOC_REPLACE_H
#define ALINUX_TALLOC_REPLACE_H

#include <errno.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/types.h>
#include <unistd.h>

#define _PUBLIC_
#define _PRIVATE_

#define HAVE_STDINT_H 1
#define HAVE_SYS_AUXV_H 1
#define HAVE_GETAUXVAL 1
#define HAVE_VA_COPY 1
#define HAVE_INTPTR_T 1
#define HAVE_CONSTRUCTOR_ATTRIBUTE 1
#define HAVE_PRAGMA_INIT 1

#ifndef MIN
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#endif
#ifndef MAX
#define MAX(a, b) ((a) > (b) ? (a) : (b))
#endif

/* Normally written by the waf build into a generated version header. */
#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 6
#define TALLOC_BUILD_VERSION_RELEASE 0

/* Zeroes memory in a way the compiler cannot optimise away. */
void *memset_explicit(void *s, int c, size_t n);

#endif
