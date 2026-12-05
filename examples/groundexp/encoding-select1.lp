% Ground explosion for the maxAS=1 rows: the encoding of encoding.lp plus "select exactly one element".
% With one answer set per shot, the empty selection (allowed by encoding.lp) can come first; it derives nothing to
% forbid, so each system stopped early at a different shot. Requiring a selection makes every shot forbid one new
% element, the same task for every system. (At maxAS=2 the second answer set always selects, so encoding.lp stays.)

sel(X)  :- dom(X), not nsel(X).
nsel(X) :- dom(X), not sel(X).
:- sel(X), sel(Y), X != Y.
p(X1, X2, X3, X4, X5, X6) :- sel(X1), sel(X2), sel(X3), sel(X4), sel(X5), sel(X6).

some :- sel(X).
:- not some.
