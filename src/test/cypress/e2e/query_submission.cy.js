/*
 * SPDX LGPL-2.1-or-later
 * Copyright (C) 2026 The eXist-db Authors
 */

// Who may run a query is decided by the database (the submission attribute of
// <xquery> in conf.xml, default "authenticated"), and a cursor belongs to the
// user who created it. These tests assume that default.

const admin = { username: 'admin', password: '' };
const user = { username: 'submission-test-user', password: 'submission-test' };

const runAsAdmin = query => cy.request({ url: '/api/eval', method: 'POST', auth: admin, body: { query } });

describe('/api/query, /api/eval — who may submit a query', () => {
  before(() => {
    runAsAdmin(`
      if (sm:user-exists('${user.username}')) then ()
      else sm:create-account('${user.username}', '${user.password}', 'guest', ())
    `);
  });

  after(() => {
    runAsAdmin(`
      if (sm:user-exists('${user.username}')) then sm:remove-account('${user.username}') else ()
    `);
  });

  for (const url of ['/api/query', '/api/eval']) {
    it(`POST ${url} — refuses a request without a login`, () => {
      cy.request({ url, method: 'POST', body: { query: '1 + 1' }, failOnStatusCode: false })
        .then(response => {
          expect(response.status).to.eq(401);
          // says no more than that: no reason, no setting
          expect(response.body).to.deep.eq({ error: 'Access denied' });
        });
    });

    it(`POST ${url} — runs the query of a user who is logged in`, () => {
      cy.request({ url, method: 'POST', auth: user, body: { query: '1 + 1' } })
        .then(response => {
          expect(response.status).to.eq(200);
        });
    });
  }

  describe('a cursor belongs to the user who created it', () => {
    let adminCursor;
    let userCursor;

    before(() => {
      cy.request({ url: '/api/query', method: 'POST', auth: admin, body: { query: '("a", "b")' } })
        .then(response => { adminCursor = response.body.cursor; });
      cy.request({ url: '/api/query', method: 'POST', auth: user, body: { query: '("c", "d")' } })
        .then(response => { userCursor = response.body.cursor; });
    });

    it('another user cannot fetch from it', () => {
      cy.request({ url: `/api/query/${adminCursor}/results`, auth: user, failOnStatusCode: false })
        .then(response => {
          expect(response.status).to.eq(404);
        });
    });

    it('another user cannot close it', () => {
      cy.request({ url: `/api/query/${adminCursor}`, method: 'DELETE', auth: user })
        .then(response => {
          expect(response.body.closed).to.eq(false);
        });
      cy.request({ url: `/api/query/${adminCursor}/results`, auth: admin })
        .then(response => {
          expect(response.status).to.eq(200);
          expect(response.body).to.have.length(2);
        });
    });

    it('its owner fetches from it', () => {
      cy.request({ url: `/api/query/${userCursor}/results`, auth: user })
        .then(response => {
          expect(response.status).to.eq(200);
          expect(response.body).to.have.length(2);
        });
    });

    it('a member of the dba group fetches from it and closes it', () => {
      cy.request({ url: `/api/query/${userCursor}/results`, auth: admin })
        .then(response => {
          expect(response.status).to.eq(200);
        });
      cy.request({ url: `/api/query/${userCursor}`, method: 'DELETE', auth: admin })
        .then(response => {
          expect(response.body.closed).to.eq(true);
        });
    });

    it('an unknown cursor is answered the same as one of somebody else', () => {
      cy.request({
        url: '/api/query/00000000-0000-0000-0000-000000000000/results', auth: admin, failOnStatusCode: false
      }).then(response => {
        expect(response.status).to.eq(404);
      });
    });
  });
});
