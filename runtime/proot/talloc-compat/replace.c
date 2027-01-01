/* Helpers talloc expects from Samba's replace library. */
#include "replace.h"

void *memset_explicit(void *s, int c, size_t n)
{
	volatile unsigned char *p = s;
	while (n--) {
		*p++ = (unsigned char)c;
	}
	return s;
}
