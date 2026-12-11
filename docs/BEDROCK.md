# Using the models in your own AWS account (Amazon Bedrock)

If your organisation has models switched on in Amazon Bedrock, ResearchZosho can use them as its model: Claude, Llama, Amazon
Nova, Qwen, Mistral and the others Bedrock hosts, and Bedrock's embedding models for comparing texts by meaning. It uses **your
own AWS sign-in**. Nothing of that sign-in is saved by ResearchZosho, and what you may use is decided in your AWS account, the
same way as for everything else you do there.

You need two things on the machine: ResearchZosho, and the AWS command line (`aws`, version 2:
https://aws.amazon.com/cli/). If you already use `aws` for your work, you have it.

## 1. Sign in to AWS, the way you usually do

Most organisations use single sign-on:

```
aws configure sso          # once, to set it up: it asks for your organisation's start address and makes a profile
aws sso login              # each day or so, when the sign-in has run out
```

If you were given access keys instead, `aws configure` stores them, once.

If you have more than one profile, note the name of the one that may use Bedrock. Below it is called `research`.

## 2. See what your account offers

```
researchzosho bedrock models --region us-east-1 --profile research
```

It lists the models in that region in three groups: models that write and reason, inference profiles, and embedding models.
Some newer models, among them the recent Claude models, are called only through an **inference profile**. For those, use the
profile's id, which begins with a region group such as `us.` or `eu.`, in place of the model's own id.

Leave `--profile` out to use your default profile, and `--region` out when your AWS configuration already names a region.

## 3. Try one, and use it

```
researchzosho bedrock use us.anthropic.claude-sonnet-4-20250514-v1:0 --region us-east-1 --profile research --embed
```

This sends one small request to the model. If it answers, the model becomes this library's model and the choice is written
into the settings. `--embed` also tries Amazon's Titan Text Embeddings V2 and uses it for comparing texts by meaning; leave it
out to go on comparing texts by their words, which works everywhere.

`researchzosho bedrock test <model>` does the trying without changing anything.

**Which embedding model.** `--embed` alone uses Amazon's Titan Text Embeddings V2. `--embed cohere.embed-multilingual-v3` or
`--embed us.cohere.embed-v4:0` uses one of Cohere's. For a library in more than one language Cohere's are the better choice:
asked how close an English sentence and the same sentence in Japanese are, Cohere Multilingual v3 and Embed v4 both said 0.67
and Titan V2 said 0.49, with an unrelated sentence at 0.36, 0.26 and 0.08. After changing the embedding model, index the library
again: `researchzosho rebuild`. It takes about 20 minutes for a thousand entries.

If the library's service is running, restart it afterwards, so that it uses the new model:

- Linux: `systemctl --user restart researchzosho`
- macOS: `launchctl kickstart -k gui/$(id -u)/org.researchzosho.librarian`
- Windows: `researchzosho service uninstall`, then `researchzosho service install`. If you gave `--port` or `--host` when you
  installed it, give them again.

`bedrock use` prints the command for your system.

## When it says you are not allowed

The message tells you what AWS answered. Almost always it is one of two things, and both are settled in the AWS account, not
on your machine:

- **The model is not switched on.** In the AWS console, under Amazon Bedrock, "Model access" lists the models of each region
  and whether the account may use them. Anthropic's models ask for a short form to be filled in once per account.
- **Your group or role may not call it.** Give the policy in the next section to whoever manages the account.

"Your AWS sign-in is not accepted any more" means the sign-in has run out: `aws sso login` again.

## For the person who manages the AWS account

ResearchZosho calls Bedrock's Converse API for chat and InvokeModel for embeddings, signed with the user's own credentials
(Signature Version 4). A group or permission set needs this much. Narrow the resources to the models you want to allow:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "UseTheModels",
      "Effect": "Allow",
      "Action": ["bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"],
      "Resource": [
        "arn:aws:bedrock:*::foundation-model/anthropic.claude-*",
        "arn:aws:bedrock:*::foundation-model/amazon.titan-embed-*",
        "arn:aws:bedrock:*:*:inference-profile/*"
      ]
    },
    {
      "Sid": "SeeWhatThereIs",
      "Effect": "Allow",
      "Action": ["bedrock:ListFoundationModels", "bedrock:ListInferenceProfiles"],
      "Resource": "*"
    }
  ]
}
```

In AWS GovCloud (US) the ARNs begin `arn:aws-us-gov:`, and in the China regions `arn:aws-cn:`. A call through an inference
profile needs the profile AND the foundation models behind it to be allowed, in every region the profile routes to.
`SeeWhatThereIs` is only for `researchzosho bedrock models`; without it everything else still works.

Requests go to `bedrock-runtime.<region>.amazonaws.com` and `bedrock.<region>.amazonaws.com` over HTTPS and nowhere else.
Usage is billed to the account like any other Bedrock use, and appears in CloudTrail under the user's identity.

## For a service with accounts

A service with several accounts ([ACCOUNTS.md](ACCOUNTS.md)) can give every library a Bedrock model as the service's model. The
service signs in to AWS, never the libraries: each library sends its calls to the service's node, and the node signs them with the
service's own AWS identity and counts them like any other model's. A library under the service reads no AWS sign-in of its own,
whatever its settings say. On the machine that runs the service:

```
researchzosho settings set drive bedrock:us-east-1
researchzosho settings set model us.anthropic.claude-sonnet-4-20250514-v1:0
researchzosho models set default --prices 3/15
```

The node finds its AWS identity where AWS's own tools look, in this order:

1. the AWS environment variables: `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` and `AWS_SESSION_TOKEN`;
2. a container service's credentials address: the task role on Amazon ECS, or EKS Pod Identity;
3. the `aws` command, when it is installed: any of its sign-ins, and the profile `bedrock.profile` names;
4. the machine's own role: an EC2 instance profile. It is not asked when `AWS_EC2_METADATA_DISABLED` is `true`.

Temporary credentials are renewed five minutes before they run out. `bedrock.endpoint` sends the signed calls to another address
than AWS's own, such as a VPC endpoint or a FIPS endpoint: `researchzosho settings set bedrock.endpoint https://bedrock.vpce.example`.
There is no setting for the partition: the region decides it, and `bedrock.endpoint` covers any other address.

The service's role needs `bedrock:InvokeModel` on the models it offers, and nothing else: the service does not list the models
and does not stream. For a model called through an inference profile, allow the profile and the models behind it in every region
the profile routes to, as in the section above. Give the service's identity only this policy: the node passes only the two calls
the program makes (Converse for an answer, InvokeModel for embeddings), for the models the service names and in the shape the
program makes them, and refuses any other.

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "TheServicesModels",
      "Effect": "Allow",
      "Action": "bedrock:InvokeModel",
      "Resource": [
        "arn:aws:bedrock:us-east-1:111122223333:inference-profile/us.anthropic.claude-sonnet-4-20250514-v1:0",
        "arn:aws:bedrock:*::foundation-model/anthropic.claude-sonnet-4-20250514-v1:0",
        "arn:aws:bedrock:us-east-1::foundation-model/amazon.titan-embed-text-v2:0"
      ]
    }
  ]
}
```

When AWS refuses a call, a person is told "The service's model could not be used just now. Whoever runs the service can see why
in the service's log." The service's log has AWS's answer and what usually puts it right. Nothing of AWS's answer reaches a
library or a person: no account number and no role name from it.

## The settings it writes

| setting | meaning |
|---|---|
| `drive = bedrock` | use Amazon Bedrock. `bedrock:us-east-1` names the region in the same line |
| `bedrock.region` | the AWS region the models are in |
| `bedrock.profile` | the AWS profile to sign in with, when it is not your default |
| `model` | a Bedrock model id, or an inference profile's id or ARN |
| `bedrock.context` | how many tokens the model keeps in mind, when you know it. Bedrock cannot be asked, so ResearchZosho uses what is known of the model's family, and a cautious 32,000 for a model it does not know |
| `embed = bedrock`, `embed.model` | an embedding model on Bedrock. Titan Text Embeddings V2 unless you name another |
| `bedrock.endpoint` | for a service with accounts: where the service's signed calls go instead of AWS's own address, such as a VPC endpoint |

A web search inside a research run still uses the search services you set up. Bedrock replaces only the model.
