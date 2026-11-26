#ifndef TEKIT_FILED_H
#define TEKIT_FILED_H

/* Request loop of the filed child: reads and answers 4-byte length framed requests on fd. */
void filed_main(int fd);

#endif
