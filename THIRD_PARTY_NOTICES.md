# Third-party notices

## SAE generic trouble-code descriptions

`core/src/main/resources/dtc/sae_generic.tsv` is built from the generic trouble-code dataset in
[OBDex](https://github.com/foerbsnavi/OBDex).

OBDex's data files are released under the Creative Commons CC0 1.0 Universal public-domain
dedication, so they may be copied, modified and redistributed — including commercially — without
restriction or required attribution. This notice is kept as a courtesy and for provenance.

Only the SAE-defined generic codes (P0xxx, P2xxx, the generic P3xxx, B0xxx, C0xxx, U0xxx, U3xxx)
are included. Manufacturer-specific codes (P1xxx, B1/B2xxx, C1/C2xxx, U1/U2xxx) are not described
from a generic list, because the same code means different things on different makes; those come
only from a verified, make-specific definition.

OBDex notes that SAE J2012 itself remains copyrighted and that its descriptions are independently
written, referencing the publicly known code identifiers rather than reproducing the SAE document
text.

## Bundled DBC presets

`core/src/main/resources/dbc/*.dbc` (`ford_cgea1_2_ptcan_2011.dbc`, `ford_cgea1_2_bodycan_2011.dbc`,
`nissan_xterra_2011.dbc`) are from [opendbc](https://github.com/commaai/opendbc), used for the CAN
monitor's optional signal decoding. They are reverse-engineered and partial.

opendbc is distributed under the MIT License:

> Copyright (c) 2020, Comma.ai, Inc.
>
> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
> associated documentation files (the "Software"), to deal in the Software without restriction,
> including without limitation the rights to use, copy, modify, merge, publish, distribute,
> sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
> furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or
> substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
> NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
> NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
> DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT
> OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
