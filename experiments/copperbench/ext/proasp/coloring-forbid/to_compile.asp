c1(V) :- v(V), not c2(V), not c3(V), not c4(V), not c5(V).
c2(V) :- v(V), not c1(V), not c3(V), not c4(V), not c5(V).
c3(V) :- v(V), not c1(V), not c2(V), not c4(V), not c5(V).
c4(V) :- v(V), not c1(V), not c2(V), not c3(V), not c5(V).
c5(V) :- v(V), not c1(V), not c2(V), not c3(V), not c4(V).
:- e(V,W), c1(V), c1(W).
:- e(V,W), c2(V), c2(W).
:- e(V,W), c3(V), c3(W).
:- e(V,W), c4(V), c4(W).
:- e(V,W), c5(V), c5(W).
:- nogood_c1(X), c1(X).
:- nogood_c2(X), c2(X).
:- nogood_c3(X), c3(X).
:- nogood_c4(X), c4(X).
:- nogood_c5(X), c5(X).
