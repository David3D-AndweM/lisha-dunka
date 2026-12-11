Lisha Dunka — Principal Software Engineering Architecture Review

My honest assessment: Lisha Dunka has the foundation of a potentially serious music technology company, but the current development plan is still closer to a feature-oriented application specification than a globally scalable music streaming architecture.

If I were appointed Principal Software Engineer or Chief Technology Architect for Lisha Dunka, I would not throw away your technology choices. Most of them are good.

However, I would make some fundamental architectural changes before allowing the development team to build too much on the current design.

The objective should be to build a platform that can eventually compete with established music streaming services, while solving problems that are particularly important in African markets:

* Different currencies and payment systems.
* Mobile money integration.
* Expensive or unreliable internet connectivity.
* Artists operating independently across multiple countries.
* Music licensing and royalty distribution across territories.
* High-volume audio delivery.
* Fraudulent streams and manipulation of charts.
* International artist payments.
* Millions of listeners accessing the platform simultaneously.

Let’s approach this as an enterprise architecture review.

1. First: What I would change in your technology stack

Your existing stack:

Component	Current technology
Web frontend	Next.js + React
Backend	Kotlin + Spring Boot
Cache	Redis
Object storage	MinIO
Database	PostgreSQL
Mobile/Desktop	Flutter
Infrastructure	Docker

I would retain almost all of it, but introduce several additional technologies and architectural layers.

Recommended technology architecture

CLIENT APPLICATIONS

Next.js Web · Flutter Android · Flutter iOS · Flutter Desktop · Admin Portal

API GATEWAY / EDGE LAYER

Authentication · Rate Limiting · Routing · API Versioning

KOTLIN + SPRING BOOT DOMAIN SERVICES

Identity & Access

Artist Management

Music Catalogue

Streaming & Playback

Royalty Engine

Payments & Wallets

Playlists & Library

Recommendations

Events & Tickets

Promotions & Advertising

Charts & Awards

Analytics & Reporting

EVENT-DRIVEN INFRASTRUCTURE

Kafka / Message Broker · Background Workers · Event Processing

PostgreSQL

Transactional database

Redis

Caching and sessions

MinIO / S3

Audio and media storage

ClickHouse

Streaming analytics

OpenSearch

Music discovery

CDN

Global media delivery

Docker · Kubernetes · CI/CD · Monitoring · Security

This is the direction I would take. Importantly, this is a logical architecture, not a recommendation to deploy 12 independent microservices immediately.

Technology-by-technology recommendations

Technology	Decision	My recommendation
Next.js + React		Excellent for web, SEO and artist dashboards.
Kotlin + Spring Boot		Strong enterprise backend foundation.
PostgreSQL		Primary transactional database.
Redis		Caching, rate limiting, ephemeral state.
MinIO		Object storage, with S3 compatibility.
Flutter		Android, iOS and desktop applications.
Docker		Containerisation.
Kafka		Event streaming and asynchronous processing.
ClickHouse		Large-scale streaming analytics.
OpenSearch		Music search and discovery.
CDN		Global music delivery.
Kubernetes		Container orchestration when operationally justified.
OpenTelemetry		Distributed observability.

One correction: MinIO is an object storage system, not a complete music delivery solution. You will need a media-processing pipeline and CDN in front of your storage.

2. The biggest architectural change: Stop thinking of music as just uploaded files

This is probably my most important recommendation.

A music platform is not simply a database containing songs, albums and users.

It is a digital music distribution, rights management, streaming, analytics and financial settlement system.

These are different engineering domains.

For example, when an artist uploads a song, the platform must do much more than save an MP3.

Recommended music ingestion pipeline

* Artist uploads music
    Original audio, cover artwork, metadata and rights information.
* Upload validation
    Validate file type, size, audio format, metadata and malware.
* Rights verification
    Confirm ownership, contributors, licensing and distribution permissions.
* Audio processing
    Transcoding, loudness normalisation, audio analysis and waveform generation.
* Generate streaming formats
    Create multiple audio qualities and streaming-ready versions.
* Store media assets
    Save originals and processed versions in object storage.
* Publish to catalogue
    Make the song discoverable after all required checks pass.
* Distribute through CDN
    Deliver the audio to listeners across Africa and internationally.

Introduce a dedicated Media Processing Engine

I would use:

* FFmpeg for audio transcoding.
* Background workers for processing.
* S3-compatible object storage.
* CDN for delivery.
* HLS or another suitable adaptive streaming approach where appropriate.

Support multiple audio qualities, for example:

* 64 kbps for low-data environments.
* 128 kbps for standard listening.
* 256 kbps for higher-quality listening.

These are starting profiles, not mandatory universal settings. Select codecs and bitrates based on device compatibility, audio quality and bandwidth.

Why this matters: Someone listening in rural Zambia on an unstable mobile connection should not have the same streaming experience as someone using fibre internet in London.

That is a product and architecture requirement, not merely a frontend feature.

3. Redesign your user and permission architecture

Your current user categories are:

* Artist
* Listener
* Artist Manager
* Platform Manager
* Promoter
* Event Organiser

I would change the underlying design.

Do not build the system around mutually exclusive user types.

A person can be an artist, a listener and an event organiser simultaneously.

Instead, implement a central Identity and Access Management system with role-based and resource-based permissions.

Recommended architecture

Role	Responsibilities
Listener	Stream, download, follow, playlist and purchase
Artist	Manage artist profile, catalogue and releases
Artist Manager	Manage authorised artists and financial reports
Label Manager	Manage multiple artists and catalogue rights
Promoter	Promote authorised releases and events
Event Organiser	Create events, ticketing and settlements
Finance Officer	Reconciliation, royalty and payment operations
Content Moderator	Review uploads, reports and content violations
Platform Administrator	System configuration and privileged administration

Introduce:

RBAC + ABAC

* RBAC: Role-Based Access Control.
* ABAC: Attribute-Based Access Control.

For example, an artist manager should only manage artists who have explicitly authorised that manager.

A platform administrator should not automatically be able to modify financial records without an auditable process.

I would also introduce:

* Multi-factor authentication.
* Audit logs.
* Session management.
* Device management.
* OAuth 2.0 / OpenID Connect.
* Fine-grained permission policies.

Keycloak is worth evaluating for identity management rather than building your entire authentication infrastructure from scratch.

4. Build the financial and royalty engine as a first-class system

This is where I would invest serious engineering effort.

Your Streamshare concept is good, but it needs a much more rigorous financial architecture.

Spotify-style streamshare is not simply:

Artist streams / Total streams × Revenue

You need to establish what revenue is eligible, what streams qualify, which rights holders are entitled to payment, and what contractual deductions apply.

A. Separate five financial engines

1. Revenue Collection Engine

Collect revenue from subscriptions, advertising, partnerships and other monetisation.

2. Stream Verification Engine

Determine whether listening activity qualifies as a legitimate monetisable stream.

3. Royalty Calculation Engine

Calculate eligible streams, revenue pools, territories, contractual rates and rights-holder shares.

4. Rights Distribution Engine

Split royalties between artists, producers, labels and other authorised rights holders.

5. Payment and Settlement Engine

Manage balances, payment instructions, reconciliation, fees, taxes and international payouts.

B. Recommended mathematical model

For an illustrative subscription royalty pool:

P = R_e \times \alpha

Where:

* = Available royalty pool.
* = Eligible net music revenue.
* = Percentage allocated to music royalties.

Then:

S_a = \frac{V_a}{V_t}

Where:

* = Artist’s streamshare.
* = Artist’s eligible streams.
* = Total eligible streams.

Artist allocation:

E_a = P \times S_a

However, the final payable amount must account for the rights-holder splits, applicable contractual arrangements, withholding and other agreed adjustments.

Example

Assume:

Metric	Amount
Eligible net revenue	$100,000
Royalty allocation	60%
Royalty pool	$60,000
Total eligible streams	10,000,000
Artist’s eligible streams	100,000
Artist’s streamshare	1%
Artist’s allocated royalty	$600

This is an illustrative model, not a claim about Spotify’s actual royalty rate or a recommended universal contractual rate.

C. The critical thing I would introduce: A double-entry financial ledger

Non-negotiable

Never implement artist earnings using a simple database column such as:

artist.balance = 500

That is insufficient for an international financial platform.

Build an immutable double-entry ledger.

Every financial transaction must have:

* Transaction ID.
* Debit account.
* Credit account.
* Currency.
* Amount.
* Reference.
* Timestamp.
* Transaction status.
* Reconciliation status.

For example:

Account	Debit	Credit
Royalty expense	$600	—
Artist payable	—	$600

The ledger must support reversals through compensating transactions, rather than silently editing historical entries.

Also introduce:

* Multi-currency balances.
* Exchange-rate records.
* Settlement batches.
* Minimum payout thresholds.
* Tax documentation.
* Payment-provider reconciliation.
* Failed-payment handling.
* Refunds and chargebacks.

For Africa, payment integration should be provider-independent.

Your payment architecture should support different providers and methods, including mobile money, bank transfers and cards, depending on each market.

Do not hardcode MTN Mobile Money, Airtel Money or any single payment provider into your core business logic.

Build a payment adapter architecture.

D. Stream fraud prevention

This is another major component missing from the original plan.

Imagine someone creates 1,000 automated accounts and plays their own music repeatedly.

Without stream verification, they could manipulate:

* Artist earnings.
* Top 20 charts.
* Trending music.
* Awards voting.
* Recommendations.

I would implement a Stream Integrity Engine that evaluates:

* Playback duration.
* Playback completion patterns.
* Device fingerprints and account relationships.
* Suspicious IP and network patterns.
* Repetitive listening behaviour.
* Abnormal account creation.
* Coordinated streaming activity.
* Unusual geographic traffic.
* Automated playback patterns.

Use a combination of deterministic rules, anomaly detection and manual review.

Important: don’t automatically punish artists simply because their music receives many streams. High-volume activity must be investigated in context.

5. Your streaming architecture must be designed for international traffic

I would separate the music delivery infrastructure from your primary backend.

This is extremely important.

A common architectural mistake is allowing every audio playback request to pass through the Kotlin Spring Boot application.

Your backend should authorise playback and issue a short-lived playback URL or token.

The actual audio should be delivered by the CDN.

Recommended playback process

Listener opens a song
        |
        v
Flutter / Web Application
        |
        v
Playback API
        |
        v
Authentication + Subscription Check
        |
        v
Playback Authorisation
        |
        v
Signed Playback URL / Token
        |
        v
CDN Edge Server
        |
        v
Audio Delivery
        |
        v
Playback Events
        |
        v
Stream Verification Engine

This architecture means:

* Your backend is not responsible for transferring every audio byte.
* CDN servers handle the majority of playback traffic.
* You can scale playback independently from account management.
* Listeners can receive content from geographically closer servers.
* Your database is not overwhelmed by playback requests.

Introduce a proper media delivery strategy

I recommend:

Layer	Technology / responsibility
Original audio	MinIO / S3
Transcoding	FFmpeg
Streaming formats	HLS / suitable audio formats
Delivery	Global CDN
Access control	Signed URLs / playback tokens
Offline downloads	Encrypted local media and entitlement checks
Playback telemetry	Event collection pipeline

For offline downloads, do not simply download an MP3 into a publicly accessible folder.

Introduce encrypted storage, licence expiry, account/device authorisation and playback entitlement controls.

6. Your database architecture needs to change

PostgreSQL is an excellent choice. I would not replace it.

But I would stop thinking of it as one database containing everything indefinitely.

I would divide data by business domain and workload.

Recommended data architecture

Database / system	Purpose
PostgreSQL	Users, artists, albums, rights, subscriptions, transactions
Redis	Cache, sessions, rate limits, temporary state
ClickHouse	Playback analytics, streaming statistics and large event datasets
OpenSearch	Music, artist, album and playlist discovery
MinIO / S3	Audio files, artwork, video and documents
Kafka	Asynchronous event distribution and event streams

A particularly important recommendation: Separate transactional data from analytical data.

For example, every time someone plays a song, you may generate a playback event.

At 1 million listeners, with an average of 20 playback events per listener per day:

1,000,000 \times 20 = 20,000,000

That is 20 million playback events per day.

You should not be running heavy analytics queries against the same PostgreSQL database responsible for account creation, financial settlements and artist management.

Use an event pipeline to move analytical data into ClickHouse.

PostgreSQL remains the authoritative source for financial and catalogue records.

Also: use database migrations, partition high-volume tables where justified, establish backup and point-in-time recovery, and test restoration regularly.

7. Redesign the recommendation and discovery algorithms

Your existing platform features are good, but I would not implement them as independent features with separate, disconnected logic.

Build a unified Discovery and Recommendation Engine.

I would introduce six algorithms.

Algorithm	Responsibility
Personalised Recommendation	Suggest music based on listening behaviour
Trending Engine	Detect rapidly growing music
Top 20 Ranking	Rank songs using defined popularity metrics
Artist Discovery	Introduce emerging and independent artists
Playlist Recommendation	Generate relevant playlists
Event Recommendation	Recommend events based on location and interests

A. Personalised recommendations

Use a hybrid recommendation approach.

Combine:

* Collaborative filtering.
* Content-based recommendations.
* Listening history.
* Genre preferences.
* Artist relationships.
* Geographic preferences.
* Recency.
* User feedback.

For example, someone who listens to Zambian hip-hop, Namibian rap and South African Amapiano might receive recommendations across those categories.

Don’t make geography a restriction. It should help discover music, not trap users inside their local market.

B. Top 20 trending algorithm

I would avoid ranking music exclusively by total streams.

A song released five years ago will naturally have an advantage over a song released yesterday.

Instead, introduce a time-weighted popularity model.

For example:

T = w_1V + w_2G + w_3E + w_4S

Where:

* = Recent verified listening volume.
* = Growth rate.
* = Engagement.
* = Sharing activity.
* = Weights.

Apply fraud filtering and minimum data thresholds before ranking.

You should also distinguish:

* Global Top 20.
* African Top 20.
* Country Top 20.
* Genre Top 20.
* Emerging Artists.
* Weekly Trending.

This gives artists in smaller African markets an opportunity to compete within their respective markets without being drowned out by international superstars.

C. Annual awards and voting

The voting system must be independent of ordinary likes and streams.

Implement:

* One eligible vote per category under the published rules.
* Verified accounts.
* Duplicate and automated vote detection.
* Voting-period controls.
* Auditable vote records.
* Transparent eligibility rules.
* Controlled results publication.

For public voting, ensure the system can withstand coordinated voting campaigns.

8. Add something particularly important: Music rights and licensing management

This is one of the biggest things missing from your original development plan.

If Lisha Dunka wants to operate internationally, it cannot treat music ownership as a simple field on an artist profile.

Music has different rights, and the person uploading a song is not necessarily the person who owns every right associated with it.

For example:

* Master recording rights.
* Composition rights.
* Publishing rights.
* Songwriting contributions.
* Producer agreements.
* Label ownership.
* Distribution rights.
* Territorial licensing rights.

I would introduce a Music Rights Management System

Every song should have structured metadata, including:

Field	Purpose
ISRC	Unique recording identifier
ISWC	Musical composition identifier, where available
UPC/EAN	Release identification
Primary artist	Main performing artist
Contributors	Songwriters, producers and performers
Rights holders	Parties with ownership or contractual entitlements
Ownership percentages	Agreed rights splits
Territories	Where distribution is permitted
Licensing period	When distribution is permitted
Distribution status	Active, pending, suspended or expired

For example, an artist could upload a song but have a record label owning the master recording.

Your system needs to understand this distinction before calculating and distributing royalties.

I would also introduce a rights dispute workflow, takedown management and evidence storage.

My recommendation: Design the rights management database before building the final royalty distribution engine. Otherwise, you will eventually have to redesign your financial system.

9. Introduce a proper subscription and monetisation architecture

Your original plan mentions advertising and subscriptions, but doesn’t define their architecture.

I would build a Monetisation Engine.

Recommended business models

Free tier

* Advertisements.
* Standard audio quality.
* Limited offline capabilities.
* Free music discovery.

Premium individual

* Ad-free listening.
* Offline listening.
* Higher audio quality.
* Enhanced playback controls.

Family / Group

* Multiple profiles.
* Shared subscription.
* Individual listening histories.

Artist monetisation

* Royalties.
* Promotional campaigns.
* Artist subscriptions or premium tools.
* Paid promotional opportunities with clear disclosure.

Events and ticketing

* Ticket sales.
* Organiser commissions.
* Event promotions.
* Event sponsorships.

One important African-market consideration

Do not assume that every listener has an international bank card.

Support a payment abstraction layer capable of connecting:

* MTN Mobile Money.
* Airtel Money.
* Zamtel Kwacha.
* Bank transfers.
* Visa and Mastercard.
* Other country-specific payment providers.

Not every provider operates in every country, so the payment engine must support country-specific configurations.

Also, keep currency handling precise. Store monetary amounts in integer minor units where appropriate, with explicit ISO currency codes. Do not store all financial values as floating-point numbers.

10. Introduce a proper Event and Ticketing System

I would treat this as a separate business domain, not just another feature inside the music catalogue.

Your event organisers should have their own management environment.

It should support:

* Event creation.
* Venue management.
* Ticket categories.
* Ticket inventory.
* Early-bird pricing.
* Promo codes.
* Ticket transfers.
* QR-code tickets.
* Check-in validation.
* Refunds.
* Event settlements.
* Organiser analytics.
* Fraud prevention.

One important technical requirement is inventory concurrency.

Imagine 5,000 people attempting to purchase the last 100 concert tickets simultaneously.

You must prevent overselling.

Implement atomic inventory reservations, reservation expiry, idempotent payment processing and unique ticket validation.

The ticketing system should also support webhooks and payment reconciliation independently from the music streaming system.

11. International-grade security and infrastructure

If I were reviewing this project for enterprise readiness, I would want these areas addressed before public launch.

Area	Recommended implementation
Authentication	OpenID Connect / OAuth 2.0
Authorisation	RBAC + ABAC
Encryption	TLS in transit, encryption at rest
Secrets	Centralised secrets management
API security	Rate limits, validation, abuse protection
Financial security	Immutable double-entry ledger
Auditability	Centralised audit logs
Infrastructure	Docker, infrastructure as code
CI/CD	Automated build, test and deployment pipelines
Monitoring	Prometheus + Grafana
Tracing	OpenTelemetry
Logging	Centralised structured logging
Backups	Automated backups and point-in-time recovery
Disaster recovery	Tested restoration and failover procedures
Edge security	WAF, DDoS protection and CDN

Kubernetes: Should you introduce it now?

My recommendation is no, not necessarily.

Docker is enough to start with a well-structured production deployment.

Introduce Kubernetes when the number of workloads, deployment complexity, availability requirements and operational team justify it.

Do not introduce infrastructure complexity just because Spotify, Netflix or other large companies use it.

Build for scalability, but scale the infrastructure when actual demand requires it.

Establish measurable reliability targets

I would introduce explicit SLOs (Service Level Objectives).

For example:

Metric	Initial target
Core API availability	99.9%
Playback authorisation latency	p95 under 300 ms
Music playback start	p95 under 2 seconds on suitable networks
Financial transaction integrity	100%
Successful backup verification	100% of scheduled tests
Payment reconciliation	100% of settled transactions accounted for

These are proposed targets, not current performance claims. Playback performance should be measured by network quality and geography.

12. I would reorganise your backend into business domains

This is an important architectural decision.

Your current plan lists technologies and features, but it doesn’t clearly define the boundaries of the backend.

I would use Domain-Driven Design (DDD).

Here is how I would organise the system.

Domain	Core responsibilities
Identity	Accounts, login, permissions
Artist	Artist profiles, teams and management
Catalogue	Songs, albums, EPs and metadata
Rights	Ownership, contracts and licensing
Media	Uploads, transcoding and delivery
Playback	Authorisation and listening sessions
Stream Intelligence	Verification and fraud
Royalty	Revenue allocation and earnings
Finance	Ledger, wallets and settlements
Subscription	Plans, billing and entitlements
Discovery	Search and recommendations
Social	Following, likes and sharing
Events	Events, ticketing and check-in
Promotion	Campaigns and promotional analytics
Charts	Trending, rankings and awards
Advertising	Ad inventory, delivery and reporting
Analytics	Artist, platform and business reports
Administration	Moderation, compliance and operations

Should these be separate microservices?

Not initially.

This is where I would be particularly strict as Principal Engineer.

I recommend a modular monolith first, with event-driven architecture and independently deployable services introduced when justified.

For example, initially you can have one Kotlin/Spring Boot application with carefully separated modules:

backend/
├── identity/
├── artist/
├── catalogue/
├── rights/
├── media/
├── playback/
├── stream-integrity/
├── royalty/
├── finance/
├── subscription/
├── discovery/
├── events/
├── ticketing/
├── promotion/
├── advertising/
├── analytics/
└── administration/

Each module should have:

* Defined ownership of its business logic.
* Explicit interfaces.
* Independent domain models.
* Controlled database access.
* Defined event contracts.
* Automated tests.

Avoid one enormous shared service where every module can freely modify every other module’s tables.

Later, extract high-load or operationally independent domains.

My likely extraction order would be:

* Media processing and delivery.
* Playback and stream event ingestion.
* Analytics and recommendations.
* Royalty calculation and financial settlement.
* Events and ticketing, if its scaling or operational needs justify separation.

This gives you a realistic route from a small engineering team to a global platform without prematurely operating dozens of services.

13. The African-to-global scaling strategy

I would design Lisha Dunka as a global platform from the beginning, but expand infrastructure and commercial operations progressively.

There are four major dimensions to international scalability.

1. Geographic scalability

* Country-aware configurations.
* Regional CDN delivery.
* Country-specific content availability.
* Localised pricing.
* Time-zone support.
* Language and localisation support.

2. Financial scalability

* Multi-currency ledger.
* Local payment integrations.
* International artist payouts.
* Tax and withholding rules.
* FX conversion and reconciliation.

3. Legal scalability

* Copyright licensing.
* Data protection.
* Consumer protection.
* Advertising regulations.
* Payment regulations.
* Event and ticketing regulations.

For Zambia, you should evaluate applicable requirements under the Data Protection Act and other relevant laws. For international expansion, assess GDPR where applicable and the respective laws of every market you enter.

4. Operational scalability

* Regional customer support.
* Artist verification.
* Rights dispute management.
* Content moderation.
* Financial reconciliation.
* Incident management.

My proposed expansion sequence

* Phase 1 — Zambia
    Initial market
    Validate music uploads, playback, artist earnings, payments, rights verification and listener retention.
* Phase 2 — Southern Africa
    Expand into neighbouring markets, subject to licensing and payment-provider readiness.
    Develop regional charts, localised pricing and local payment integrations.
* Phase 3 — Pan-African
    Expand into West, East and Central African markets.
    Introduce country-specific operational and financial configurations.
* Phase 4 — International
    Expand into Europe, North America and other markets.
    Establish international licensing, rights administration, regional infrastructure and global distribution partnerships.

Do not confuse being technically accessible worldwide with having the legal rights to distribute music worldwide. Those are separate requirements.

14. The development roadmap I would give your engineering team

I would not allow the team to implement every feature simultaneously.

I would establish engineering milestones, each with specific deliverables and acceptance criteria.

Lisha Dunka engineering roadmap

Suggested sequencing, not fixed calendar estimates.

Phase 1 — Core foundations

P0 · Critical

* Architecture and domain boundaries.
* Identity and access management.
* Artist and listener accounts.
* Music catalogue and metadata.
* Audio ingestion and processing.
* Playback and CDN integration.
* PostgreSQL and Redis.
* Automated testing and CI/CD.
    Deliverable: A functioning music streaming platform.

Phase 2 — Financial infrastructure

P0 · Critical

* Stream verification.
* Royalty calculation.
* Rights management.
* Double-entry ledger.
* Payment integrations.
* Artist earnings dashboard.
* Subscription and advertising infrastructure.
    Deliverable: A financially accountable music business.

Phase 3 — Discovery and engagement

P1 · High

* Personalised recommendations.
* Trending engine.
* Top 20 charts.
* Playlists.
* Social engagement.
* Artist discovery.
* Annual awards and voting.
    Deliverable: An engaging music discovery ecosystem.

Phase 4 — Commercial ecosystem

P1 · High

* Events and ticketing.
* Promoter accounts.
* Advertising marketplace.
* Artist promotional campaigns.
* Label and management accounts.
* Business intelligence.
    Deliverable: A broader music industry marketplace.

Phase 5 — Global scale

P2 · Expansion

* Regional infrastructure.
* Multi-country payments.
* Global licensing.
* Advanced fraud detection.
* Independent service scaling.
* Disaster recovery and high availability.
* Advanced machine-learning recommendations.
    Deliverable: An internationally scalable music platform.

15. Five architectural decisions I would insist on

If I were signing off the architecture as the Principal Engineer, these would be my five non-negotiable decisions:

#	Decision	Why
1	Modular monolith with clear domain boundaries	Prevent premature microservice complexity.
2	Event-driven streaming and analytics architecture	Handle millions of playback events efficiently.
3	Independent royalty and double-entry financial ledger	Protect artist earnings and financial integrity.
4	CDN-based media delivery	Support geographically distributed listeners.
5	Rights management and stream integrity	Protect the commercial and legal foundation of the platform.

There is one additional decision I would make early: build a strong automated testing and deployment culture. Architecture without operational discipline does not produce a reliable platform.

16. What I would add to your original feature specification

Your existing feature list should evolve into the following product architecture.

Platform	Recommended additional capabilities
Listener	Data-saving mode, adaptive streaming, sleep timer, cross-device synchronisation
Artist	ISRC management, rights splits, royalty statements, audience analytics
Artist Manager	Multiple artist portfolios, delegated permissions, consolidated earnings
Label	Catalogue administration, contractual splits, distribution management
Promoter	Campaign analytics, conversion tracking, promotion attribution
Event Organiser	Ticket inventory, QR validation, settlements, refunds
Platform Manager	Audit trails, fraud monitoring, financial reconciliation, compliance
Platform	Global charts, discovery, editorial playlists, awards, recommendations
Platform	Advertising marketplace and subscription management

I would also introduce a dedicated Artist Portal and Platform Operations Console rather than putting everything into one administration interface.

17. My final assessment

Lisha Dunka

Proposed architectural direction

The product vision should be bigger than a music player.

I would position Lisha Dunka as a digital music ecosystem connecting:

* Music creators.
* Listeners.
* Record labels.
* Artist managers.
* Music promoters.
* Event organisers.
* Advertisers.
* Music rights holders.
* Financial payment partners.

Your original stack is not the problem. In fact, Kotlin, Spring Boot, PostgreSQL, Redis, Flutter and Next.js give you a very respectable foundation.

The real challenge is establishing the correct business domains, data ownership, financial controls, media infrastructure and event-processing architecture.

My biggest advice: Do not spend the next six months building features and only afterwards discover that your royalty engine cannot accurately calculate rights ownership, or that your playback infrastructure cannot handle millions of listening sessions.

Build the foundations correctly.

18. The next engineering deliverable I recommend

I would turn this architecture review into a formal engineering document before implementation continues.

I would call it:

LISHA DUNKA — ENTERPRISE SOFTWARE ARCHITECTURE & TECHNICAL DESIGN SPECIFICATION (TDS)

It should contain:

* System architecture and infrastructure diagrams.
* Complete backend domain architecture.
* PostgreSQL database design and entity relationships.
* API architecture and endpoint specifications.
* Authentication and authorisation architecture.
* Audio ingestion, transcoding and delivery architecture.
* Streamshare and royalty calculation algorithms.
* Double-entry financial ledger design.
* Anti-fraud and stream verification algorithms.
* Recommendation and trending algorithms.
* Payment integration architecture.
* Mobile, web and desktop architecture.
* Security and compliance requirements.
* Docker and production deployment architecture.
* CI/CD, testing and observability.
* Disaster recovery and scalability strategy.
* Engineering standards and implementation milestones.

I would make this detailed enough that another senior engineering team could take the document, understand the system and implement it without guessing the architecture.

One final question that materially affects my architectural recommendations:

Are you intending Lisha Dunka to operate primarily as a music streaming platform that pays artists for streams, or do you ultimately want it to become a complete African music distribution ecosystem where artists can upload music and distribute it to other platforms as well?

The distinction affects your catalogue architecture, licensing, royalty engine and commercial model considerably.