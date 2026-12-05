sel(X) :- dom(X), not nsel(X).
nsel(X) :- dom(X), not sel(X).
:- sel(X), sel(Y), X != Y.
p(X1,X2,X3,X4,X5,X6) :- sel(X1), sel(X2), sel(X3), sel(X4), sel(X5), sel(X6).
:- p(X,X,X,X,X,X), forbid(X).
some :- sel(X).
:- not some.
